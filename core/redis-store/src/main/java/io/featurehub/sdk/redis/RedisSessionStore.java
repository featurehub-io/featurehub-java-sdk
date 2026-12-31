package io.featurehub.sdk.redis;

import io.featurehub.client.ClientFeatureRepository;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureHubValidationException;
import io.featurehub.client.FeatureSetSha;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.RawUpdateFeatureListener;
import io.featurehub.client.utils.FeatureStateJson;
import io.featurehub.client.utils.SafeLog;
import io.featurehub.sse.model.FeatureState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.UnifiedJedis;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Shares one copy of an environment's features between processes through Redis (feature-store.yaml redis_store):
 * each process starts with them, and receives the updates the others write even if its own FeatureHub connection
 * fails.
 *
 * <p>Creating the store attaches it: it follows the repository's raw feature updates from FeatureHub (not another
 * store's) and writes them to Redis, then loads whatever features Redis holds into the repository (source
 * {@value SOURCE}), so the repository is ready straight away, unless FeatureHub's arrived first. Every
 * {@code refreshTimeoutSeconds} it checks for features other processes have written; a refresh only reads, and never
 * takes from the repository features FeatureHub has sent that are waiting to be written, or could not be.
 *
 * <p>With a read-only config ({@code EdgeFeatureHubConfig.readOnly}, feature-store.yaml read_only) it only reads:
 * it loads the stored features at the start and then every {@code refreshTimeoutSeconds} (5 unless given), reading the
 * features and their SHA together, and never writes. It follows the repository's updates only to give the features it
 * last read again after another store's full set (a YAML store created after it), so they win whatever the order.
 * Features it can't read, a Redis that fails or has lost its features change nothing. The config closes it.
 *
 * <p>It refuses to attach (logs an error and does nothing) for a server-evaluated key, whose features were evaluated
 * for one context and must not be shared, and without an API key, as the Redis keys are named by its environment.
 *
 * <h2>Redis key layout</h2>
 * <pre>
 *   {@code <prefix>_<environmentId>}      — JSON array of FeatureState objects
 *   {@code <prefix>_<environmentId>_sha}  — the SHA of those features (featurehub-protocol.yaml encoding.sha)
 * </pre>
 *
 * <h2>Writes</h2>
 * Writes use WATCH/MULTI/EXEC (via {@link JedisPoolAdapter}) or an optimistic check-then-write (via
 * {@link UnifiedJedisAdapter}). What this process holds is merged with what Redis holds: by id, the strictly newer
 * version of each feature wins, and a feature only another process wrote is kept. Removals reach Redis too: a
 * deletion removes the feature by id even if another process wrote first, and a full set removes the features this
 * process last saw in Redis that it leaves out (one another process added since is kept). A write interrupted by
 * another process is tried again, up to {@code retryUpdateCount} times. All Redis operations of one store run one at a
 * time.
 */
public class RedisSessionStore implements RawUpdateFeatureListener {
  private static final Logger log = LoggerFactory.getLogger(RedisSessionStore.class);

  static final String SOURCE = "redis-store";

  // features that can't be made into JSON
  private static final Object UNWRITABLE = new Object();

  private final RedisStoreAdapter adapter;
  private final FeatureHubConfig config;
  private final RedisSessionStoreOptions options;
  private final String dataKey;
  private final String shaKey;
  private final boolean connected;
  // read-only mode (feature-store.yaml read_only): it only reads, and follows nothing
  private final boolean readOnly;
  // read-only mode: the features last read, given again after another store's full set. Guarded by redisLock
  private List<FeatureState> lastRead;
  // only FeatureHub's features are shared: not those this store loaded, nor another store's (a local YAML file, say)
  private static final Set<String> STORE_SOURCES = ClientFeatureRepository.STORE_SOURCES;

  private final InternalFeatureRepository repository;
  // every Redis operation of this store runs while holding this, so they happen one at a time
  private final Object redisLock = new Object();
  // the SHA of the features this store last read from Redis or wrote there; null at first, and while the repository
  // lacks something Redis has (feature-store.yaml redis_store.write.undelivered), so the next refresh gives it them
  private volatile String lastSha;
  // the features this store last read from Redis or wrote there, null until it has: what the features a full set
  // leaves out are judged against. Guarded by redisLock
  private List<FeatureState> lastFeatures;

  // guards known, unwritten, heard and pending, which change as soon as an update arrives, before it waits for redisLock
  private final Object stateLock = new Object();
  // the features this process has, from FeatureHub or Redis, whether or not they have reached Redis: null until there
  // has been a full set
  private List<FeatureState> known;
  // FeatureHub's features whose write was given up, which a refresh must not take from the repository
  private List<FeatureState> unwritten = new ArrayList<>();
  // features FeatureHub has deleted (or a full set left out) whose removal was given up, with the version this process
  // last saw: until forgotten, a stored copy of that version or older counts as not there
  private List<FeatureState> unremoved = new ArrayList<>();
  // FeatureHub's updates waiting to be written
  private int pending;
  // the updates the repository has told this store of and it follows: fewer than the repository has sent it means one is
  // applied there that this store doesn't know of yet
  private long heard;
  // a refresh found an update waiting before there was a full set: the repository still needs the stored features, so
  // it reads again as soon as the write is done
  private boolean refreshAfterWrite;
  // Redis has been read at least once. Guarded by redisLock
  private boolean readOnce;
  // a read has found features in Redis, one made by a write that then failed included: this process may have seen one
  // that has since been deleted, so it never fills an empty Redis on its own (feature-store.yaml
  // redis_store.attach.on_error.never_filled). Guarded by redisLock
  private boolean seenFeatures;
  // what a write that was then given up read in Redis, until a read or write succeeds: if Redis is emptied meanwhile,
  // it is written back with what is newer from FeatureHub, not older versions (never_filled). Guarded by redisLock
  private List<FeatureState> seenByFailedWrite;
  // the copy of each feature FeatureHub last sent, in a full set or alone: a stored copy at the same version is replaced
  // by it (feature-store.yaml redis_store.refresh_keeps_renames). Guarded by stateLock
  private final Map<Object, FeatureState> sentCopies = new HashMap<>();

  private final ScheduledExecutorService scheduler;
  // where FeatureHub's updates are written, null when it follows none
  private final Executor writer;

  // --- public constructors ---

  public RedisSessionStore(@NotNull JedisPool pool, @NotNull FeatureHubConfig config) {
    this(pool, config, RedisSessionStoreOptions.defaults());
  }

  public RedisSessionStore(
      @NotNull JedisPool pool,
      @NotNull FeatureHubConfig config,
      @NotNull RedisSessionStoreOptions options) {
    this(new JedisPoolAdapter(pool), config, options);
  }

  public RedisSessionStore(@NotNull UnifiedJedis jedis, @NotNull FeatureHubConfig config) {
    this(jedis, config, RedisSessionStoreOptions.defaults());
  }

  public RedisSessionStore(
      @NotNull UnifiedJedis jedis,
      @NotNull FeatureHubConfig config,
      @NotNull RedisSessionStoreOptions options) {
    this(new UnifiedJedisAdapter(jedis), config, options);
  }

  /** Package-private constructor used by tests to inject a mock adapter. */
  RedisSessionStore(
      @NotNull RedisStoreAdapter adapter,
      @NotNull FeatureHubConfig config,
      @NotNull RedisSessionStoreOptions options) {
    this.adapter = adapter;
    this.config = config;
    this.options = options;

    InternalFeatureRepository repo = config.getInternalRepository();
    if (repo == null) {
      throw new RuntimeException("We must have a repository to connect to");
    }

    this.repository = repo;

    this.dataKey = options.getPrefix() + "_" + config.getEnvironmentId();
    this.shaKey = dataKey + "_sha";
    this.readOnly = config.isReadOnly();

    final int interval = readOnly && !options.isRefreshTimeoutSet()
      ? RedisSessionStoreOptions.READ_ONLY_REFRESH_TIMEOUT_SECONDS : options.getRefreshTimeoutSeconds();

    // feature-store.yaml redis_store options.refreshInterval, in every mode
    if (interval <= 0) {
      throw new FeatureHubValidationException(String.format("the Redis store's refresh interval must be more than 0 " +
        "seconds, not %d", interval));
    }

    if (readOnly) {
      config.sharedStoreAttached(this);
      // only to count as attached last (feature-store.yaml read_only.configuration.needs): another store created after
      // this one would replace its features, so they are given again from memory. Nothing it hears is written
      repo.registerRawUpdateFeatureListener(this);
      readOnlyRefresh();

      this.connected = true;
      this.writer = null;
      this.scheduler = buildScheduler();
      this.scheduler.scheduleAtFixedRate(this::refreshIfChanged, interval, interval, TimeUnit.SECONDS);
      return;
    }

    if (config.isServerEvaluation()) {
      log.error("[featurehub-sdk] the Redis store can't be used with a server-evaluated API key: its features are "
        + "evaluated for one context and must not be shared. It will not be used.");
      this.connected = false;
      this.scheduler = null;
      this.writer = null;
      return;
    }

    if (config.apiKeys().isEmpty()) {
      log.error("[featurehub-sdk] the Redis store can't be used without an API key: its Redis keys are named by the "
        + "environment, so features from different places would be mixed up. It will not be used.");
      this.connected = false;
      this.scheduler = null;
      this.writer = null;
      return;
    }

    if (config.apiKeys().size() > 1) {
      log.error("[featurehub-sdk] the Redis store can't be used with several API keys: its Redis keys are named by one "
        + "environment, which would be given several environments' features. It will not be used.");
      this.connected = false;
      this.scheduler = null;
      this.writer = null;
      return;
    }

    this.writer = buildWriter();

    // before reading Redis: FeatureHub may answer meanwhile, and a streaming connection sends its full set only once
    repo.registerRawUpdateFeatureListener(this);

    refresh(true);

    this.connected = true;
    this.scheduler = buildScheduler();
    this.scheduler.scheduleAtFixedRate(this::refreshIfChanged, interval, interval, TimeUnit.SECONDS);
  }

  /** Whether the store attached: it does not for a server-evaluated key, or without an API key. */
  public boolean isConnected() {
    return connected;
  }

  // visible for testing: FeatureHub's updates are written on this, one at a time and in order, so that a write
  // waiting to be tried again doesn't hold the repository's thread
  Executor buildWriter() {
    return Executors.newSingleThreadExecutor(r -> {
      Thread t = new Thread(r, "redis-store-write");
      t.setDaemon(true);
      return t;
    });
  }

  // visible for testing
  ScheduledExecutorService buildScheduler() {
    return Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "redis-store-refresh");
      t.setDaemon(true);
      return t;
    });
  }

  // --- load and refresh ---

  /** Every refreshInterval: if another process has written (the sha has changed), load the features. */
  void refreshIfChanged() {
    if (readOnly) {
      readOnlyRefresh();
    } else {
      refresh(false);
    }
  }

  /**
   * Read-only mode (feature-store.yaml read_only.refresh): if the sha has changed, the features and their sha are read
   * together and given to the repository. Features that are missing or unreadable change nothing, and are looked for
   * again next time; so does a store that fails, or has lost its features: the repository keeps what it has.
   */
  private void readOnlyRefresh() {
    try {
      final List<FeatureState> read;

      synchronized (redisLock) {
        final String sha = adapter.get(shaKey);

        if (sha == null || sha.equals(lastSha)) {
          return;
        }

        final String[] both = adapter.readTogether(dataKey, shaKey);

        if (both[1] == null || both[1].equals(lastSha)) {
          return;
        }

        read = parseFeatures(both[0], repository);

        if (read == null) {
          return;
        }

        lastSha = both[1];
        lastRead = read;
        log.debug("[featurehub-sdk] read {} feature(s) from Redis key '{}'", read.size(), dataKey);

        // while holding redisLock, so features given again after another store's set can't follow newer ones. The
        // repository tells its listeners later, on its own thread, so this store hears it after letting go
        // the only source, so its set replaces what the repository holds whatever the versions and ids
        // (feature-store.yaml read_only.repository.full_sets)
        repository.updateFeatures(read, true, SOURCE);
      }
    } catch (Exception e) {
      log.warn("[featurehub-sdk] unable to read features from Redis, keeping the features held: {}", SafeLog.error(e));
    }
  }

  /**
   * Reads the features Redis holds, if they have changed (or, at attach, whatever there is), and gives them to the
   * repository. It only reads: if Redis has lost the features, FeatureHub's next update writes them.
   */
  private void refresh(boolean attach) {
    boolean firstRead = false;
    boolean neverFilled = false;

    try {
      synchronized (redisLock) {
        final String sha = adapter.get(shaKey);

        if (!readOnce) {
          readOnce = true;
          firstRead = !attach;
        }

        if (sha == null || (!attach && sha.equals(lastSha))) {
          // Redis holds nothing, and this process has never read features there nor written any
          neverFilled = sha == null && !attach && lastFeatures == null && !seenFeatures;
          return;
        }

        final List<FeatureState> read = parseFeatures(adapter.get(dataKey), repository);

        if (read == null) {
          lastSha = sha; // unreadable JSON is ignored until another process writes
          return;
        }

        lastFeatures = read;
        seenByFailedWrite = null;
        log.debug("[featurehub-sdk] read {} feature(s) from Redis key '{}'", read.size(), dataKey);

        // the repository applies nothing from FeatureHub between this being decided and the features being applied
        final boolean loaded = repository.updateFeaturesFromStore(this, sent -> toLoad(read, attach, sent), SOURCE);

        if (loaded) {
          lastSha = sha;
        }
      }
    } catch (Exception e) {
      log.warn("[featurehub-sdk] unable to read features from Redis, carrying on without them: {}", SafeLog.error(e));
    } finally {
      if (firstRead) {
        writeKept();
      } else if (neverFilled) {
        writeNeverFilled();
      }
    }
  }

  /**
   * What to give the repository of the features read from Redis: with FeatureHub's that could not be written, and
   * without those it deleted that could not be removed.
   *
   * @param sent how many updates the repository has sent this store that it follows, or -1 if that isn't known
   * @return null if FeatureHub has sent something these could undo
   */
  private @Nullable List<FeatureState> toLoad(@NotNull List<FeatureState> read, boolean attach, long sent) {
    synchronized (stateLock) {
      // a stored copy at the version FeatureHub sent may be from before a rename, a change of lock, type, value or
      // strategies: FeatureHub's copy is kept (feature-store.yaml redis_store.refresh_keeps_renames)
      final List<FeatureState> features = asSent(withoutUnremoved(read));

      // what Redis has, as it is or newer, need no longer be kept
      unwritten.removeIf(u -> features.stream().anyMatch(f -> sameVersionOrNewer(f, u)));

      // FeatureHub has sent something these could replace, which this store may not have been told of yet (at attach,
      // its full set came first): the write it is waiting for finds whether they have anything the repository lacks
      if (pending > 0 || (sent >= 0 && sent != heard) || (attach && known != null)) {
        // a single update, so the repository still needs these: as soon as the write is done
        if (known == null) {
          refreshAfterWrite = true;
        }

        return null;
      }

      known = merge(unwritten, features, Collections.emptySet());
      return known;
    }
  }

  /**
   * feature-store.yaml redis_store.attach.on_error: Redis was out of reach when the store attached, and has now been
   * read. What FeatureHub sent meanwhile, whose write was given up, is written now rather than with its next update.
   */
  private void writeKept() {
    final List<FeatureState> features;
    final List<FeatureState> removals;

    synchronized (stateLock) {
      if (unwritten.isEmpty() && unremoved.isEmpty()) {
        return;
      }

      features = new ArrayList<>(unwritten);
      removals = new ArrayList<>(unremoved);
      pending++;
    }

    inOrder(() -> {
      synchronized (redisLock) {
        final List<FeatureState> seen = new ArrayList<>();

        final boolean done = write(features, base -> {
          final Set<Object> removed = new HashSet<>();

          for (FeatureState f : base) {
            if (removals.stream().anyMatch(u -> same(f, u) && versionOf(f) <= versionOf(u))) {
              removed.add(identity(f));
            }
          }

          return removed;
        }, seen);

        if (!done) {
          keepUnwritten(features);
          keepUnremoved(removals);
        }
      }
    });
  }

  /**
   * feature-store.yaml redis_store.attach.on_error.never_filled: Redis was empty when first read, and the write of
   * FeatureHub's set that came later was given up. Each refresh that finds it still empty writes the features as they
   * are by then, until that works, so a process that only reads the store has some. An ordinary write, removing
   * nothing: what another process stores first is merged, and once one has, this no longer applies. Nothing is written
   * with only single features, nor while an update is waiting to be written, as that writes the whole set.
   */
  private void writeNeverFilled() {
    final List<FeatureState> features;

    synchronized (stateLock) {
      if (known == null || pending > 0) {
        return;
      }

      features = new ArrayList<>(known);
      pending++;
    }

    inOrder(() -> {
      synchronized (redisLock) {
        // read there, or written, meanwhile
        if (lastFeatures != null || seenFeatures) {
          return;
        }

        if (!write(features, base -> Collections.emptySet(), new ArrayList<>())) {
          keepUnwritten(features);
        }
      }
    });
  }

  // --- RawUpdateFeatureListener ---

  /**
   * Read-only mode: another store's full set replaced the features this one read, so they are given again, from
   * memory, as if this store had attached last (feature-store.yaml read_only.configuration.needs). Its own, the
   * application's and FeatureHub's are left alone, and nothing is written.
   */
  private void againAfter(@NotNull String source) {
    if (SOURCE.equals(source) || follows(source)) return;

    synchronized (redisLock) {
      if (lastRead != null) {
        repository.updateFeatures(lastRead, true, SOURCE);
      }
    }
  }

  /**
   * A full set: written, removing the features this store last saw in Redis that it leaves out (one another process
   * added since this one last read is not among them, so it is kept).
   */
  @Override
  public void updateFeatures(@NotNull List<FeatureState> sent, @NotNull String source) {
    if (readOnly) {
      againAfter(source);
      return;
    }

    if (!follows(source)) return;

    final List<FeatureState> features;
    final Set<Object> incoming = new HashSet<>();
    // what FeatureHub had sent that this set leaves out, at the version it was sent: if the removal is given up, a
    // stored copy of that version must not come back
    final List<FeatureState> left = new ArrayList<>();

    synchronized (stateLock) {
      // the repository keeps a newer version it holds, so the store does too: in what it knows and what it writes
      // (feature-store.yaml redis_store.on_update.full_set_with_older)
      features = withNewer(sent);
      features.forEach(f -> incoming.add(identity(f)));

      if (known != null) {
        known.stream().filter(k -> !incoming.contains(identity(k))).forEach(left::add);
      }

      known = new ArrayList<>(features);
      sentCopies.clear();
      sent.forEach(f -> sentCopies.put(identity(f), f));
      unwritten = new ArrayList<>();
      unremoved.removeIf(u -> features.stream().anyMatch(f -> same(f, u)));
      heard++;
      pending++;
    }

    inOrder(() -> {
      synchronized (redisLock) {
        final List<FeatureState> missing = new ArrayList<>();
        for (FeatureState last : lastFeatures == null ? Collections.<FeatureState>emptyList() : lastFeatures) {
          if (!incoming.contains(identity(last))) {
            missing.add(last);
          }
        }

        final Set<Object> removed = new HashSet<>();
        missing.forEach(m -> removed.add(identity(m)));

        final List<FeatureState> removingSeen = new ArrayList<>();

        if (!write(features, base -> removed, removingSeen)) {
          keepUnwritten(features);
          left.addAll(missing);
          left.addAll(removingSeen);
          keepUnremoved(left);
        }
      }
    });
  }

  /** One feature: written, removing nothing. With Redis empty it is written with the whole set, never alone. */
  @Override
  public void updateFeature(@NotNull FeatureState feature, @NotNull String source) {
    if (readOnly || !follows(source)) return;

    synchronized (stateLock) {
      final FeatureState before = sentCopies.get(identity(feature));
      if (before == null || versionOf(feature) >= versionOf(before)) {
        sentCopies.put(identity(feature), feature);
      }

      if (known != null) {
        // FeatureHub's copy, at the same version too: the known one may be from before a rename
        known = merge(Collections.singletonList(feature), without(known, feature, versionOf(feature)),
          Collections.emptySet());
      }
      unremoved.removeIf(u -> same(feature, u));
      heard++;
      pending++;
    }

    inOrder(() -> {
      synchronized (redisLock) {
        if (!write(Collections.singletonList(feature), base -> Collections.emptySet(), new ArrayList<>())) {
          keepUnwritten(Collections.singletonList(feature));
        }
      }
    });
  }

  /**
   * A deletion removes the stored feature with that id (or, with no id, that key) even if another process wrote
   * first. A feature made again with the same key has a new id, so it is kept.
   */
  @Override
  public void deleteFeature(@NotNull FeatureState feature, @NotNull String source) {
    if (readOnly || !follows(source)) return;

    final List<FeatureState> seen = new ArrayList<>();
    seen.add(feature);

    synchronized (stateLock) {
      if (known != null) {
        known.stream().filter(k -> same(k, feature)).forEach(seen::add);
        known = without(known, feature);
      }
      sentCopies.values().removeIf(f -> same(f, feature));
      unwritten = without(unwritten, feature);
      heard++;
      pending++;
    }

    inOrder(() -> {
      synchronized (redisLock) {
        synchronized (stateLock) {
          // the write of the feature itself may have been given up since the deletion arrived
          unwritten = without(unwritten, feature);
        }

        if (lastFeatures != null) {
          lastFeatures.stream().filter(l -> same(l, feature)).forEach(seen::add);
        }

        if (seenByFailedWrite != null) {
          seenByFailedWrite.stream().filter(l -> same(l, feature)).forEach(seen::add);
          seenByFailedWrite = without(seenByFailedWrite, feature);
        }

        final boolean done = write(Collections.emptyList(), base -> {
          final Set<Object> removed = new HashSet<>();

          for (FeatureState s : base) {
            if (same(s, feature)) {
              removed.add(identity(s));
            }
          }

          return removed;
        }, seen);

        if (!done) {
          keepUnremoved(seen);
        }
      }
    });
  }

  /**
   * Writes an update on the store's own thread, after those before it, and then counts it as written. Retrying a write
   * Redis refused can take a while, and must not hold the repository's thread, which tells its listeners.
   */
  private void inOrder(@NotNull Runnable write) {
    try {
      writer.execute(() -> {
        try {
          write.run();
        } finally {
          written();
        }
      });
    } catch (RejectedExecutionException e) {
      // closed
      written();
    }
  }

  /** An update has been written, or given up: if a refresh is waiting for it, it reads Redis now. */
  private void written() {
    final boolean refreshNow;

    synchronized (stateLock) {
      pending--;
      refreshNow = pending == 0 && refreshAfterWrite;

      if (refreshNow) {
        refreshAfterWrite = false;
      }
    }

    if (refreshNow) {
      refresh(false);
    }
  }

  /** What could not be removed, not what FeatureHub has sent again since, with the version last seen of each. */
  private void keepUnremoved(@NotNull List<FeatureState> features) {
    synchronized (stateLock) {
      for (FeatureState f : features) {
        if (known == null || known.stream().noneMatch(k -> same(k, f))) {
          unremoved.add(f);
        }
      }
    }
  }

  // holding stateLock: a stored copy of a feature whose removal was given up counts as not there, unless it is newer
  private @NotNull List<FeatureState> withoutUnremoved(@NotNull List<FeatureState> features) {
    if (unremoved.isEmpty()) {
      return features;
    }

    final List<FeatureState> result = new ArrayList<>(features);
    result.removeIf(f -> unremoved.stream().anyMatch(u -> same(f, u) && versionOf(f) <= versionOf(u)));
    return result;
  }

  @Override
  public void close() {
    if (scheduler != null) {
      scheduler.shutdownNow();
    }

    if (writer instanceof ExecutorService) {
      ((ExecutorService) writer).shutdownNow();
    }
  }

  private static boolean follows(@NotNull String source) {
    return !STORE_SOURCES.contains(source);
  }

  // by id if there is one: a feature made again with the same key has a new id, and is another feature
  /** a delete is matched by id when both have one, otherwise by key */
  private static boolean same(@NotNull FeatureState f, @NotNull FeatureState deleted) {
    return deleted.getId() != null && f.getId() != null ? deleted.getId().equals(f.getId())
      : (deleted.getKey() != null && deleted.getKey().equals(f.getKey()));
  }

  private static @NotNull List<FeatureState> without(@NotNull List<FeatureState> features, @NotNull FeatureState gone) {
    final List<FeatureState> result = new ArrayList<>(features);
    result.removeIf(f -> same(f, gone));
    return result;
  }

  // without the copy of that feature at that version or older
  private static @NotNull List<FeatureState> without(@NotNull List<FeatureState> features, @NotNull FeatureState gone,
                                                     long upTo) {
    final List<FeatureState> result = new ArrayList<>(features);
    result.removeIf(f -> identity(f).equals(identity(gone)) && versionOf(f) <= upTo);
    return result;
  }

  /**
   * The full set, with each feature this process holds at a newer version (known, or not yet written) in place of the
   * set's, if it has the same id and key. One whose key differs has been renamed, and the set's is used. Must hold
   * stateLock.
   */
  private @NotNull List<FeatureState> withNewer(@NotNull List<FeatureState> set) {
    final List<FeatureState> held = new ArrayList<>(unwritten);

    if (known != null) {
      held.addAll(known);
    }

    final List<FeatureState> result = new ArrayList<>(set.size());

    for (FeatureState f : set) {
      FeatureState newest = f;

      for (FeatureState h : held) {
        if (identity(h).equals(identity(f)) && Objects.equals(h.getKey(), f.getKey())
            && versionOf(h) > versionOf(newest)) {
          newest = h;
        }
      }

      result.add(newest);
    }

    return result;
  }

  /**
   * The stored features, with FeatureHub's copy of each at the same version in place of the stored one: the one it
   * last sent, in a full set or alone, or else the known one. Must hold stateLock.
   */
  private @NotNull List<FeatureState> asSent(@NotNull List<FeatureState> stored) {
    final Map<Object, FeatureState> held = new HashMap<>();

    if (known != null) {
      known.forEach(k -> held.put(identity(k), k));
    }

    final List<FeatureState> result = new ArrayList<>(stored.size());

    for (FeatureState s : stored) {
      final FeatureState sent = sentCopies.get(identity(s));
      final FeatureState k = held.get(identity(s));
      result.add(sent != null && versionOf(sent) == versionOf(s) ? sent
        : k != null && versionOf(k) == versionOf(s) ? k : s);
    }

    return result;
  }

  private static boolean sameVersionOrNewer(@NotNull FeatureState f, @NotNull FeatureState than) {
    return identity(f).equals(identity(than)) && versionOf(f) >= versionOf(than);
  }

  /** FeatureHub's features that could not be written (not those it has deleted since), for a refresh to keep. */
  private void keepUnwritten(@NotNull List<FeatureState> features) {
    synchronized (stateLock) {
      final List<FeatureState> held = new ArrayList<>();

      for (FeatureState f : features) {
        if (known == null || known.stream().anyMatch(k -> identity(k).equals(identity(f)))) {
          held.add(f);
        }
      }

      unwritten = merge(held, unwritten, Collections.emptySet());
    }
  }

  // --- write ---

  /**
   * Writes the incoming features, removing the ones {@code removing} picks from what it is merged with, holding
   * redisLock. That is what Redis holds or, if it holds nothing, the whole set this process knows of (never a lone
   * feature); with neither nothing is written. A write that another process interrupted, or that failed, is tried
   * again after the backoff, up to retryUpdateCount times.
   *
   * @return false if it was given up
   */
  private boolean write(@NotNull List<FeatureState> incoming,
                        @NotNull Function<List<FeatureState>, Set<Object>> removing,
                        @NotNull List<FeatureState> removingSeen) {
    Exception failure = null;

    for (int attempt = 0; attempt < options.getRetryUpdateCount(); attempt++) {
      if (attempt > 0) {
        try {
          Thread.sleep(options.getBackoffTimeoutMs());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return false;
        }
      }

      final Object[] written = new Object[2];

      try {
        final boolean done = adapter.watchedUpdate(dataKey, shaKey, current -> {
          written[0] = null;
          written[1] = null;
          final String currentSha = current[1];
          final List<FeatureState> held = currentSha == null ? null : parseFeatures(current[0], repository);

          if (held != null) {
            seenFeatures = true;
            seenByFailedWrite = held;
          }

          final List<FeatureState> stored;
          final List<FeatureState> base;

          synchronized (stateLock) {
            // what could not be removed before is left out, which removes it
            stored = held == null ? null : withoutUnremoved(held);
            base = stored != null ? stored : (known != null ? withSeen(known) : lastFeatures);
          }

          if (base == null) {
            // Redis holds nothing and this process has no full set: never write a lone feature as the whole set. The
            // repository has it all the same, so a refresh must not take it away
            keepUnwritten(incoming);
            return null;
          }

          final Set<Object> removed = removing.apply(base);

          // the stored copies it is removing, which may be newer than this process has seen: if the write is given up,
          // a refresh must not bring them back
          if (stored != null) {
            stored.stream().filter(f -> removed.contains(identity(f))).forEach(removingSeen::add);
          }

          if (incoming.isEmpty() && removed.isEmpty()) {
            return null;
          }

          final List<FeatureState> toWrite = merge(incoming, base, removed);
          final String sha = FeatureSetSha.sha(toWrite);

          // a sha can outlive the features it is for
          if (stored != null && sha.equals(currentSha)) {
            // nothing changes: ours are the same, or all older
            written[0] = sha;
            written[1] = toWrite;
            return null;
          }

          final String json = serializeFeatures(toWrite, repository);
          if (json == null) {
            written[1] = UNWRITABLE;
            return null;
          }

          written[0] = sha;
          written[1] = toWrite;
          return new String[] {json, sha};
        });

        if (done) {
          if (written[1] == UNWRITABLE) {
            // it would be no different if tried again
            return false;
          }

          if (written[0] != null) {
            @SuppressWarnings("unchecked")
            final List<FeatureState> features = (List<FeatureState>) written[1];
            wrote((String) written[0], features);
          }

          return true;
        }

        failure = null; // another process wrote in between
      } catch (Exception e) {
        failure = e;
        log.warn("[featurehub-sdk] unable to write features to Redis, trying again: {}", SafeLog.error(e));
      }
    }

    log.error("[featurehub-sdk] gave up writing features to Redis after {} attempts", options.getRetryUpdateCount(),
      failure);
    return false;
  }

  /** What Redis now holds, which it may have had already. */
  private void wrote(@NotNull String sha, @NotNull List<FeatureState> features) {
    synchronized (stateLock) {
      // merged with what another process wrote, it may have features that the repository lacks: the next refresh
      // gives it them
      lastSha = known != null && FeatureSetSha.sha(known).equals(sha) ? sha : null;
      unwritten.removeIf(u -> features.stream().anyMatch(f -> sameVersionOrNewer(f, u)));
      unremoved = new ArrayList<>();
    }

    lastFeatures = features;
    seenByFailedWrite = null;
  }

  // holding redisLock and stateLock: what a failed write saw in Redis, with what is newer from FeatureHub
  private @NotNull List<FeatureState> withSeen(@NotNull List<FeatureState> features) {
    return seenByFailedWrite == null ? features : merge(features, seenByFailedWrite, Collections.emptySet());
  }

  /**
   * The stored features without the removed ones, then each incoming feature replacing an older copy (or added): by
   * id, incoming wins only if strictly newer (a missing feature counts as version -1). A feature only in Redis, which
   * another process wrote, is kept.
   */
  static @NotNull List<FeatureState> merge(@NotNull List<FeatureState> incoming,
                                           @NotNull List<FeatureState> stored,
                                           @NotNull Set<Object> removed) {
    final Map<Object, FeatureState> result = new LinkedHashMap<>();

    for (FeatureState s : stored) {
      if (!removed.contains(identity(s))) {
        result.put(identity(s), s);
      }
    }

    for (FeatureState f : incoming) {
      final FeatureState existing = result.get(identity(f));

      if (versionOf(f) > (existing == null ? -1 : versionOf(existing))) {
        result.put(identity(f), f);
      }
    }

    return new ArrayList<>(result.values());
  }

  // --- helpers ---

  // features are identified by id (a feature's key can change); by key only if one has no id
  private static @NotNull Object identity(@NotNull FeatureState fs) {
    return fs.getId() != null ? fs.getId() : Objects.toString(fs.getKey());
  }

  private static long versionOf(FeatureState fs) {
    return fs.getVersion() == null ? 0L : fs.getVersion();
  }

  @Nullable
  private static List<FeatureState> parseFeatures(
      @Nullable String json, @NotNull InternalFeatureRepository repo) {
    if (json == null || json.isEmpty()) return null;
    try {
      return FeatureStateJson.readFeatures(repo.getJsonObjectMapper(), json);
    } catch (Exception e) {
      log.warn("[featurehub-sdk] unreadable features in Redis, ignoring them: {}", SafeLog.error(e));
      return null;
    }
  }

  @Nullable
  private static String serializeFeatures(
      @NotNull List<FeatureState> features, @NotNull InternalFeatureRepository repo) {
    try {
      // "" is a value, which the mapper may leave out
      return FeatureStateJson.writeFeatures(repo.getJsonObjectMapper(), features);
    } catch (Exception e) {
      log.warn("[featurehub-sdk] unable to write features as JSON for Redis: {}", SafeLog.error(e));
      return null;
    }
  }

  /**
   * The SHA of a set of features (featurehub-protocol.yaml encoding.sha).
   *
   * @deprecated use {@link FeatureSetSha#sha}
   */
  @Deprecated
  static String computeSha(List<FeatureState> features) {
    return FeatureSetSha.sha(features);
  }
}
