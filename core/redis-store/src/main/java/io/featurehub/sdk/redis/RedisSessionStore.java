package io.featurehub.sdk.redis;

import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureSetSha;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.RawUpdateFeatureListener;
import io.featurehub.client.utils.FeatureStateJson;
import io.featurehub.sse.model.FeatureState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.UnifiedJedis;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Shares one copy of an environment's features between processes through Redis (feature-store.yaml redis_store):
 * each process starts with them, and receives the updates the others write even if its own FeatureHub connection
 * fails.
 *
 * <p>Creating the store attaches it: it loads whatever features Redis holds into the repository (source
 * {@value SOURCE}), so the repository is ready straight away, then follows the repository's raw feature updates from
 * every other source and writes them back, and every {@code refreshTimeoutSeconds} checks for features other
 * processes have written.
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

  private final RedisStoreAdapter adapter;
  private final FeatureHubConfig config;
  private final RedisSessionStoreOptions options;
  private final String dataKey;
  private final String shaKey;
  private final boolean connected;
  // every Redis operation of this store runs while holding this, so they happen one at a time
  private final Object redisLock = new Object();
  // the SHA and features this store last read from Redis or wrote there
  private volatile String lastSha;
  private List<FeatureState> lastFeatures = Collections.emptyList();
  private final ScheduledExecutorService scheduler;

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

    this.dataKey = options.getPrefix() + "_" + config.getEnvironmentId();
    this.shaKey = dataKey + "_sha";

    if (config.isServerEvaluation()) {
      log.error("[featurehub-sdk] the Redis store can't be used with a server-evaluated API key: its features are "
        + "evaluated for one context and must not be shared. It will not be used.");
      this.connected = false;
      this.scheduler = null;
      return;
    }

    if (config.apiKeys().isEmpty()) {
      log.error("[featurehub-sdk] the Redis store can't be used without an API key: its Redis keys are named by the "
        + "environment, so features from different places would be mixed up. It will not be used.");
      this.connected = false;
      this.scheduler = null;
      return;
    }

    loadFromRedis(repo);

    repo.registerRawUpdateFeatureListener(this);

    this.connected = true;
    this.scheduler = buildScheduler();
    this.scheduler.scheduleAtFixedRate(
      this::refreshIfChanged,
      options.getRefreshTimeoutSeconds(),
      options.getRefreshTimeoutSeconds(),
      TimeUnit.SECONDS);
  }

  /** Whether the store attached: it does not for a server-evaluated key, or without an API key. */
  public boolean isConnected() {
    return connected;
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

  /** At attach: read the sha key and, if it is set, load the features. */
  private void loadFromRedis(@NotNull InternalFeatureRepository repo) {
    try {
      synchronized (redisLock) {
        final String sha = adapter.get(shaKey);
        lastSha = sha;

        if (sha != null) {
          load(repo);
        }
      }
    } catch (Exception e) {
      log.error("[featurehub-sdk] unable to read features from Redis, carrying on without them", e);
    }
  }

  /** Every refreshInterval: if another process has written (the sha has changed), load the features. */
  void refreshIfChanged() {
    try {
      final InternalFeatureRepository repo = config.getInternalRepository();
      if (repo == null) {
        return;
      }

      synchronized (redisLock) {
        final String sha = adapter.get(shaKey);

        if (sha == null || sha.equals(lastSha)) {
          return;
        }

        lastSha = sha;
        load(repo);
      }
    } catch (Exception e) {
      log.warn("[featurehub-sdk] error checking Redis for features other processes wrote", e);
    }
  }

  // holding redisLock
  private void load(@NotNull InternalFeatureRepository repo) {
    final List<FeatureState> features = parseFeatures(adapter.get(dataKey), repo);

    if (features == null) {
      return; // unreadable JSON is ignored
    }

    lastFeatures = features;
    log.debug("[featurehub-sdk] loaded {} feature(s) from Redis key '{}'", features.size(), dataKey);
    repo.updateFeatures(features, SOURCE);
  }

  // --- RawUpdateFeatureListener ---

  /**
   * A full set: written, removing the features this store last saw in Redis that it leaves out (one another process
   * added since this one last read is not among them, so it is kept).
   */
  @Override
  public void updateFeatures(@NotNull List<FeatureState> features, @NotNull String source) {
    if (SOURCE.equals(source)) return;

    synchronized (redisLock) {
      final Set<Object> incoming = new HashSet<>();
      features.forEach(f -> incoming.add(identity(f)));

      final Set<Object> removed = new HashSet<>();
      for (FeatureState last : lastFeatures) {
        if (!incoming.contains(identity(last))) {
          removed.add(identity(last));
        }
      }

      write(features, stored -> removed);
    }
  }

  /** One feature: written, removing nothing. */
  @Override
  public void updateFeature(@NotNull FeatureState feature, @NotNull String source) {
    if (SOURCE.equals(source)) return;

    synchronized (redisLock) {
      write(Collections.singletonList(feature), stored -> Collections.emptySet());
    }
  }

  /**
   * A deletion removes the stored feature with that id (or, with no id, that key) even if another process wrote
   * first. A feature made again with the same key has a new id, so it is kept.
   */
  @Override
  public void deleteFeature(@NotNull FeatureState feature, @NotNull String source) {
    if (SOURCE.equals(source)) return;

    synchronized (redisLock) {
      write(Collections.emptyList(), stored -> {
        final Set<Object> removed = new HashSet<>();

        for (FeatureState s : stored) {
          if (feature.getId() != null ? feature.getId().equals(s.getId())
                : (feature.getKey() != null && feature.getKey().equals(s.getKey()))) {
            removed.add(identity(s));
          }
        }

        return removed;
      });
    }
  }

  @Override
  public void close() {
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  // --- write ---

  /**
   * Writes the incoming features, removing the ones {@code removing} picks from what Redis holds; holding redisLock.
   * A write another process interrupted is tried again after the backoff, up to retryUpdateCount times.
   */
  private void write(@NotNull List<FeatureState> incoming,
                     @NotNull Function<List<FeatureState>, Set<Object>> removing) {
    final InternalFeatureRepository repo = config.getInternalRepository();
    if (repo == null) return;

    for (int attempt = 0; attempt < options.getRetryUpdateCount(); attempt++) {
      final Object[] written = new Object[2];

      final boolean done;
      try {
        done = adapter.watchedUpdate(dataKey, shaKey, current -> {
          final String currentSha = current[1];
          final List<FeatureState> stored = currentSha == null ? null : parseFeatures(current[0], repo);
          final Set<Object> removed = removing.apply(stored == null ? Collections.emptyList() : stored);

          if (stored == null && incoming.isEmpty()) {
            // Redis holds nothing and there is nothing to add
            return null;
          }

          final List<FeatureState> toWrite = stored == null ? new ArrayList<>(incoming) : merge(incoming, stored, removed);
          final String sha = FeatureSetSha.sha(toWrite);

          written[0] = sha;
          written[1] = toWrite;

          if (sha.equals(currentSha)) {
            // nothing changes: ours are the same, or all older
            return null;
          }

          final String json = serializeFeatures(toWrite, repo);
          if (json == null) {
            written[0] = null;
            return null;
          }

          return new String[] {json, sha};
        });
      } catch (Exception e) {
        log.error("[featurehub-sdk] unable to write features to Redis", e);
        return;
      }

      if (done) {
        if (written[0] != null) {
          lastSha = (String) written[0];
          @SuppressWarnings("unchecked")
          final List<FeatureState> features = (List<FeatureState>) written[1];
          lastFeatures = features;
        }

        return;
      }

      // another process wrote in between
      if (attempt < options.getRetryUpdateCount() - 1) {
        try {
          Thread.sleep(options.getBackoffTimeoutMs());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
    }

    log.error("[featurehub-sdk] gave up writing features to Redis after {} attempts: other processes kept writing",
      options.getRetryUpdateCount());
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
      return repo.getJsonObjectMapper().readFeatureStates(json);
    } catch (Exception e) {
      log.warn("[featurehub-sdk] unreadable features in Redis, ignoring them", e);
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
      log.warn("[featurehub-sdk] unable to write features as JSON for Redis", e);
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
