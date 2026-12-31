package io.featurehub.client;

import io.featurehub.client.usage.FeatureHubUsageValue;
import io.featurehub.client.usage.UsageEvent;
import io.featurehub.client.usage.UsageFeaturesCollection;
import io.featurehub.client.usage.UsageProvider;
import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.javascript.JavascriptServiceLoader;
import io.featurehub.sse.model.FeatureRolloutStrategy;
import io.featurehub.sse.model.SSEResultState;
import io.featurehub.strategies.matchers.MatcherRegistry;
import io.featurehub.strategies.percentage.PercentageMumurCalculator;
import io.featurehub.client.utils.SafeLog;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.stream.Collectors;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ClientFeatureRepository implements InternalFeatureRepository {
  /**
   * The sources of the SDK's own feature stores (feature-store.yaml raw_feature_updates.sources). Any source whose name
   * ends in "-store" is a store too, an application's own included: see {@link #isStoreSource(String)}.
   */
  public static final Set<String> STORE_SOURCES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
    "redis-store", "local-yaml-store", "local-session-store", "memcache-store", "snapshot-store")));

  private static class RawListener {
    final OrderedTasks tasks;
    // the updates that are not from a store it has been sent, whether or not it has been told of them. Guarded by
    // applyLock
    long sent;

    RawListener(OrderedTasks tasks) {
      this.tasks = tasks;
    }
  }

  private static class Callback<T> implements RepositoryEventHandler {
    private final List<Callback<T>> handlers;
    public final Consumer<T> callback;
    // what this listener was last told, so close() can tell it Stale before NotReady if it last heard Ready. Only
    // read and written by the task telling the listeners, which can run on more than one thread in turn
    @Nullable volatile T lastTold;

    public Callback(List<Callback<T>> handlers, Consumer<T> callback) {
      this.handlers = handlers;
      this.handlers.add(this);
      this.callback = callback;
    }

    @Override
    public void cancel() {
      this.handlers.remove(this);
    }
  }

  static final String YAML_STORE_SOURCE = "local-yaml-store";

  /**
   * A source is a store's if its name ends in "-store", an application's own store included (my-cache-store, say).
   * Every other source is FeatureHub, or stands for it (feature-store.yaml raw_feature_updates.which_are_stores). A
   * store's features are not FeatureHub's answer, and a copy in it from before a rename does not undo the rename.
   */
  public static boolean isStoreSource(@Nullable String source) {
    return source != null && source.endsWith("-store") && source.length() > "-store".length();
  }

  private static final Logger log = LoggerFactory.getLogger(ClientFeatureRepository.class);
  // feature-key, feature-state
  private final Map<String, FeatureStateBase<?>> features = new ConcurrentHashMap<>();
  private final Map<UUID, FeatureStateBase<?>> featuresById = new ConcurrentHashMap<>();
  @NotNull private ExecutorService executor;
  // has a full set of features ever been received? Guarded by stateLock.
  private volatile boolean hasReceivedInitialState = false;
  private volatile Readiness readiness = Readiness.NotReady;
  // featurehub-protocol.yaml repository.connection_failed and environment_stale, each set once for a connection, and
  // cleared when another replaces it (transport.replaced_connection.starts_afresh). Guarded by stateLock.
  private volatile boolean connectionFailed = false;
  private volatile boolean environmentStale = false;
  // how many connections have replaced the first: a queued connection event about an earlier one is not told
  // (repository.connection_events.still_true). Guarded by stateLock
  private volatile long connection;
  // the connection each flag was set for: a replacement clears only an earlier one's, not what the new one reports
  // as it is made. Guarded by stateLock
  private long failedFor;
  private long staleFor;
  // readiness and the connection flags change together, and their broadcasts must keep the order they happened in
  private final Object stateLock = new Object();
  // updates are applied, and queued for the raw listeners, one at a time: a full set removes the features it lacks,
  // which must not include one arriving meanwhile. Taken before stateLock
  private final Object applyLock = new Object();
  // the context features now belong to (transport.context_of_features). Guarded by applyLock
  @Nullable private String contextHeader;
  // how many times it has changed: a request for a, then b, then a again is still for an earlier context
  // (transport.context_of_features.changed_back). Guarded by applyLock
  private long contextChanges;
  // the context change (contextChanges) whose full set has arrived, -1 if none has since one was made. Guarded by
  // applyLock
  private long setArrivedForContext = -1;
  // between a change of context and its first full set (repository.update_rule_new_context). Guarded by applyLock
  private boolean awaitingContextSet;
  // FeatureHub (a source that is not a store) has sent a full set for the current context, so a store's copy at the
  // version held with another key or type is out of date (repository.out_of_date_store). Guarded by applyLock
  private boolean sourceSetForContext;
  // FeatureHub has sent a full set, whatever the context, or in read-only mode the shared store has: a YAML store's
  // features are then ignored
  // (feature-store.yaml yaml.store.after_featurehub). Guarded by applyLock
  private boolean sourceSetEver;
  // the source (not a store) has sent a full set for the current context on the current connection: the same context
  // asked for again needs nothing (polling_transport.context_changed.same_context)
  private volatile boolean sourceAnswered;
  // while applyForContext holds applyLock: what is told to listeners once it is released
  private final ThreadLocal<List<Runnable>> deferred = new ThreadLocal<>();
  private final List<Callback<Readiness>> readinessListeners = new CopyOnWriteArrayList<>();
  private final List<Callback<ConnectionEvent>> connectionEventListeners = new CopyOnWriteArrayList<>();
  private final List<Callback<FeatureRepository>> newStateAvailableHandlers = new ArrayList<>();
  private final List<Callback<FeatureState<?>>> featureUpdateHandlers = new ArrayList<>();
  private final List<FeatureValueInterceptorHolder> featureValueInterceptors = new ArrayList<>();
  private final List<ExtendedFeatureValueInterceptor> extendedFeatureValueInterceptors =
      new ArrayList<>();
  // each has its own queue: it is told of updates in order, and a slow one (say Redis) doesn't hold the others up
  private final Map<RawUpdateFeatureListener, RawListener> rawUpdateFeatureListeners =
      Collections.synchronizedMap(new LinkedHashMap<>());
  // readiness changes and connection events. Added to while holding stateLock, so they are told in the order they
  // happened
  /**
   * How long close waits for a listener still being told something: a second at most, as the listener may be waiting
   * for the thread that closes (featurehub-protocol.yaml repository.connection_events.no_locks).
   */
  private static final long CLOSE_WAIT_MS = 1000;
  private final OrderedTasks notifications = new OrderedTasks(this::execute);
  private final List<Callback<UsageEvent>> usageHandlers = new ArrayList<>();
  @Nullable private volatile Runnable readNotHeldHandler;
  private UsageProvider usageProvider = new UsageProvider.DefaultUsageProvider();

  private JavascriptObjectMapper jsonConfigObjectMapper;
  private final ApplyFeature applyFeature;

  public ClientFeatureRepository(ExecutorService executor, ApplyFeature applyFeature) {
    jsonConfigObjectMapper = JavascriptServiceLoader.load();

    this.executor = executor;

    this.applyFeature =
        applyFeature == null
            ? new ApplyFeature(new PercentageMumurCalculator(), new MatcherRegistry())
            : applyFeature;
  }

  public ClientFeatureRepository(int threadPoolSize) {
    this(getExecutor(threadPoolSize), null);
  }

  public ClientFeatureRepository() {
    this(1);
  }

  public ClientFeatureRepository(ExecutorService executor) {
    this(executor == null ? getExecutor(1) : executor, null);
  }

  protected static ExecutorService getExecutor(int threadPoolSize) {
    int maxThreads = Math.max(threadPoolSize, 10);
    return new ThreadPoolExecutor(
        3,
        maxThreads,
        0L,
        TimeUnit.MILLISECONDS,
        new LinkedBlockingQueue<>(),
        new FeatureHubThreadFactory());
  }

  public void setJsonConfigObjectMapper(@NotNull JavascriptObjectMapper jsonConfigObjectMapper) {
    this.jsonConfigObjectMapper = jsonConfigObjectMapper;
  }

  public @NotNull Readiness getReadyness() {
    return getReadiness();
  }

  @Override
  public @NotNull Readiness getReadiness() {
    return readiness;
  }

  @Override
  public @NotNull FeatureRepository registerValueInterceptor(
      boolean allowFeatureOverride, @NotNull FeatureValueInterceptor interceptor) {
    featureValueInterceptors.add(
        new FeatureValueInterceptorHolder(allowFeatureOverride, interceptor));

    return this;
  }

  @Override
  public @NotNull FeatureRepository registerValueInterceptor(
      @NotNull ExtendedFeatureValueInterceptor interceptor) {
    extendedFeatureValueInterceptors.add(interceptor);
    return this;
  }

  @Override
  public @NotNull FeatureRepository registerRawUpdateFeatureListener(
      @NotNull RawUpdateFeatureListener listener) {
    synchronized (applyLock) {
      rawUpdateFeatureListeners.putIfAbsent(listener, new RawListener(new OrderedTasks(this::execute)));
    }

    return this;
  }

  @Override
  public void registerUsageProvider(@NotNull UsageProvider provider) {
    this.usageProvider = provider;
  }

  @Override
  public @NotNull RepositoryEventHandler registerNewFeatureStateAvailable(
      @NotNull Consumer<FeatureRepository> callback) {
    return new Callback<>(newStateAvailableHandlers, callback);
  }

  @Override
  public @NotNull RepositoryEventHandler registerFeatureUpdateAvailable(
      @NotNull Consumer<FeatureState<?>> callback) {
    return new Callback<>(featureUpdateHandlers, callback);
  }

  @Override
  public @NotNull RepositoryEventHandler registerUsageStream(
      @NotNull Consumer<UsageEvent> callback) {
    return new Callback<>(usageHandlers, callback);
  }

  /**
   * featurehub-protocol.yaml repository.notifications: a bye changes nothing (the connection is being re-established
   * and the features held are still the latest known), a failure means the connection has stopped for good.
   */
  @Override
  public void notify(@NotNull SSEResultState state, @NotNull String source) {
    log.trace("received state {} from {}", state, source);

    if (state == SSEResultState.FAILURE) {
      if (supersededReport(source, () -> connectionFailed(source))) {
        return;
      }

      connectionFailed(source);
    }
  }

  /**
   * repository.connection_failed: raised once. Before any full set readiness is Failed (final), after one it goes
   * from Ready to Stale (or stays Stale) and the last features keep being evaluated.
   */
  private void connectionFailed(@NotNull String source) {
    final Readiness changedTo;

    synchronized (stateLock) {
      // once for a connection
      if (connectionFailed && failedFor == connection) {
        return;
      }

      connectionFailed = true;
      failedFor = connection;
      changedTo = changeReadinessLocked(hasReceivedInitialState ?
        (readiness == Readiness.Ready ? Readiness.Stale : readiness) :
        (readiness == Readiness.NotReady ? Readiness.Failed : readiness));
      queueBroadcastLocked(changedTo, ConnectionEvent.ConnectionFailed);
    }

    log.warn("[featurehub-sdk] the connection to FeatureHub ({}) has failed for good, {}", source,
      hasReceivedInitialState ? "the last features received will keep being used" : "no features were received");

    afterApply(notifications::start);
  }

  @Override
  public void markEnvironmentStale() {
    if (supersededReport("unknown", this::markEnvironmentStale)) {
      return;
    }

    synchronized (stateLock) {
      if (environmentStale && staleFor == connection) {
        return;
      }

      environmentStale = true;
      staleFor = connection;
      // with no features ever received, readiness is unchanged
      queueBroadcastLocked(changeReadinessLocked(readiness == Readiness.Ready ? Readiness.Stale : readiness),
        ConnectionEvent.EnvironmentStale);
    }

    log.warn("[featurehub-sdk] FeatureHub says this environment is stale: its features will not be updated again, " +
      "the last features received will keep being used");

    afterApply(notifications::start);
  }

  @Override
  public long currentContext(@Nullable String contextHeader) {
    synchronized (applyLock) {
      if (!Objects.equals(contextHeader, this.contextHeader)) {
        this.contextHeader = contextHeader;
        contextChanges++;
        awaitingContextSet = true;
        // out_of_date_store.context_change: the rule starts again until FeatureHub's set for the new context
        sourceSetForContext = false;
        sourceAnswered = false;
      }

      return contextChanges;
    }
  }


  // for tests: the context recorded
  @Nullable String currentContextHeader() {
    synchronized (applyLock) {
      return contextHeader;
    }
  }

  @Override
  public boolean applyForContext(long context, @NotNull Runnable apply) {
    final List<Runnable> outer = deferred.get();
    final List<Runnable> tells = outer != null ? outer : new ArrayList<>();
    boolean current = false;

    try {
      synchronized (applyLock) {
        current = context == contextChanges;

        if (current) {
          deferred.set(tells);

          try {
            apply.run();
          } finally {
            if (outer == null) {
              deferred.remove();
            }
          }
        } else {
          log.trace("[featurehub-sdk] ignoring what a request for an earlier context brought");
        }
      }
    } finally {
      // listeners are told once applyLock is released: an executor may run them here
      if (outer == null) {
        tells.forEach(Runnable::run);
      }
    }

    return current;
  }

  /** Runs tell now, or once applyForContext has released applyLock if it is applying. */
  private void afterApply(@NotNull Runnable tell) {
    final List<Runnable> tells = deferred.get();

    if (tells != null) {
      tells.add(tell);
    } else {
      tell.run();
    }
  }

  @Override
  public void contextChanging() {
    synchronized (applyLock) {
      // a request made as the context changed (a passive read on another thread, say) has already brought its full
      // set: nothing is awaited, and going Stale would have the context asked for again (polling_transport
      // .one_connection)
      if (contextChanges > 0 && setArrivedForContext == contextChanges) {
        return;
      }

      synchronized (stateLock) {
        // never NotReady: the old features are still held and evaluated until the new context's arrive
        queueBroadcastLocked(changeReadinessLocked(readiness == Readiness.Ready ? Readiness.Stale : readiness), null);
      }
    }

    notifications.start();
  }

  /**
   * @return the new readiness if it changed, otherwise null. Must hold stateLock.
   */
  private @Nullable Readiness changeReadinessLocked(@NotNull Readiness newReadiness) {
    if (newReadiness == readiness) {
      return null;
    }

    readiness = newReadiness;
    return newReadiness;
  }

  @Override
  public boolean isConnectionFailed() {
    return connectionFailed;
  }

  @Override
  public boolean isEnvironmentStale() {
    return environmentStale;
  }

  @Override
  public @NotNull RepositoryEventHandler addConnectionEventListener(@NotNull Consumer<ConnectionEvent> listener) {
    final Callback<ConnectionEvent> callback;

    synchronized (stateLock) {
      callback = new Callback<>(connectionEventListeners, listener);

      // a listener added late is told at once, connection failed before environment stale, if still true by then
      if (connectionFailed) {
        final long about = failedFor;
        notifications.add(() -> tellIfStillTrue(listener, ConnectionEvent.ConnectionFailed, about));
      }

      if (environmentStale) {
        final long about = staleFor;
        notifications.add(() -> tellIfStillTrue(listener, ConnectionEvent.EnvironmentStale, about));
      }
    }

    notifications.start();

    return callback;
  }

  @Override
  public void updateFeatures(
      @NotNull List<io.featurehub.sse.model.FeatureState> features, @NotNull String source) {
    updateFeatures(features, false, source);
  }

  /**
   * A full set (featurehub-protocol.yaml repository.notifications.features): each feature is applied by the update
   * rule, every held feature not in the set is removed (keys code has only asked for are kept), and readiness becomes
   * Ready unless the connection has failed or the environment is stale. Readiness is only broadcast when it changes.
   */
  @Override
  public void updateFeatures(
      List<io.featurehub.sse.model.FeatureState> states, boolean force, @NotNull String source) {
    if (states == null) {
      // not a full set, so nothing is applied or removed and readiness doesn't change
      log.error("[featurehub-sdk] ignoring a set of features from {} that is not a list", source);
      return;
    }

    if (unreadableStoreSet(states, source)) {
      return;
    }

    if (supersededReport(source, () -> updateFeatures(states, force, source))) {
      return;
    }

    final Runnable tell;

    synchronized (applyLock) {
      if (sourceSetEver && YAML_STORE_SOURCE.equals(source)) {
        // as a full set it would remove every feature not in the file, and FeatureHub may not send them again
        log.warn("[featurehub-sdk] ignoring the features of a local YAML store loaded after FeatureHub sent its features");
        return;
      }

      tell = applyFeaturesLocked(states, force, source);
    }

    afterApply(tell);
  }

  @Override
  public boolean updateFeaturesFromStore(
      @NotNull RawUpdateFeatureListener store,
      @NotNull LongFunction<@Nullable List<io.featurehub.sse.model.FeatureState>> features,
      @NotNull String source) {
    final Runnable tell;

    synchronized (applyLock) {
      final RawListener listener = rawUpdateFeatureListeners.get(store);
      final List<io.featurehub.sse.model.FeatureState> states = features.apply(listener == null ? -1 : listener.sent);

      if (states == null || unreadableStoreSet(states, source)) {
        return false;
      }

      tell = applyFeaturesLocked(states, false, source);
    }

    afterApply(tell);
    return true;
  }

  /**
   * Must hold applyLock.
   *
   * @return tells the listeners, to be run once applyLock has been released
   */
  private @NotNull Runnable applyFeaturesLocked(
      @NotNull List<io.featurehub.sse.model.FeatureState> states, boolean force, @NotNull String source) {
    log.trace("received {} features from {}", states.size(), source);

    final boolean initial = !hasReceivedInitialState;
    // the first full set after a change of context replaces everything held, whatever the versions
    // (repository.update_rule_new_context). A listener told of this set may change the context while it is applied:
    // the set is then the previous context's (changed_by_a_listener)
    final long changes = contextChanges;
    final boolean replaceAll = awaitingContextSet;
    boolean changed = false;
    final Set<String> keys = new HashSet<>();
    final List<io.featurehub.sse.model.FeatureState> valid = new ArrayList<>(states.size());
    // a full set from the source, not a store's, replaces a held feature with its key and another id
    final boolean fromSource = !isStoreSource(source);

    // repository.out_of_date_store: the features held that this store's set has an out of date copy of are kept, under
    // their keys, and the set counts as containing them. Another feature the set has under a kept one's new key is
    // ignored, whatever the versions and order (key_in_use). The out of date copies are set aside before one feature
    // is taken for each key, so one under a key another feature now has is not taken in its place (key_held_twice)
    final Set<UUID> kept = new HashSet<>();
    final Map<String, UUID> keptKeys = new HashMap<>();
    List<io.featurehub.sse.model.FeatureState> current = states;

    if (!fromSource && !force && sourceSetForContext) {
      current = new ArrayList<>(states.size());

      for (io.featurehub.sse.model.FeatureState fs : states) {
        final FeatureStateBase<?> holder = fs == null ? null : outOfDateCopyOf(fs);

        if (holder == null) {
          current.add(fs);
          continue;
        }

        kept.add(fs.getId());
        keys.add(holder.feature.key);

        if (!holder.feature.key.equals(fs.getKey())) {
          keptKeys.put(holder.feature.key, fs.getId());
        }

        // not applied, but passed on with the rest of the set, as it was before it was set aside
        if (validFeature(fs, source)) {
          valid.add(fs);
        }
      }
    }

    final List<io.featurehub.sse.model.FeatureState> chosen = oneForEachKey(current, fromSource);

    for (io.featurehub.sse.model.FeatureState fs : chosen) {
      // an invalid feature is not applied, and its key counts as not in the set
      if (validFeature(fs, source)) {
        valid.add(fs);

        if (kept.contains(fs.getId())
            || (keptKeys.containsKey(fs.getKey()) && !keptKeys.get(fs.getKey()).equals(fs.getId()))) {
          continue;
        }

        keys.add(fs.getKey());

        if (updateFeatureInternal(fs, force || replaceAll, fromSource, source)) {
          changed = true;
        } else {
          // rejected (a store's copy from before a rename, say), so nothing changes: the feature stays under the key it
          // is held with, which isn't the set's (repository.renamed_feature)
          final FeatureStateBase<?> holder = fs.getId() == null ? null : featuresById.get(fs.getId());

          if (holder != null) {
            keys.add(holder.feature.key);
          }
        }
      }
    }

    // the features this set no longer has have been removed (a feature only asked for by code has no state, and is
    // kept)
    for (FeatureStateBase<?> holder : new ArrayList<>(features.values())) {
      final io.featurehub.sse.model.FeatureState held = holder.feature.fs;
      if (held != null && !keys.contains(holder.feature.key)) {
        removeFeature(holder, held);
        changed = true;
      }
    }

    // only what was applied: a store must not keep or share an invalid feature
    queueForRawListenersLocked(l -> l.updateFeatures(valid, source), source);

    final boolean contextChangedMeanwhile = changes != contextChanges;

    if (!contextChangedMeanwhile) {
      awaitingContextSet = false;
      setArrivedForContext = changes;

      if (fromSource) {
        sourceSetForContext = true;
        sourceAnswered = true;
      }
    }

    // FeatureHub's set, or in read-only mode the shared store's, which is the only source and gives its sets forced
    // (feature-store.yaml yaml.store.after_featurehub, read_only.repository.full_sets)
    if (fromSource || (force && !YAML_STORE_SOURCE.equals(source))) {
      sourceSetEver = true;
    }

    synchronized (stateLock) {
      final Readiness changedTo;
      hasReceivedInitialState = true;

      // once the connection has failed or the environment is stale nothing will bring the features up to date, so
      // they are applied but readiness stays Stale. Failed is final.
      if (readiness == Readiness.Failed) {
        changedTo = null;
      } else if (connectionFailed || environmentStale || contextChangedMeanwhile) {
        changedTo = changeReadinessLocked(Readiness.Stale);
      } else {
        changedTo = changeReadinessLocked(Readiness.Ready);
      }

      queueBroadcastLocked(changedTo, null);
    }

    final boolean anyChanged = changed;

    return () -> {
      startRawListeners();

      if (initial) {
        broadcastInitialStateToUsage(valid);
      } else if (anyChanged) {
        broadcastNewFeatureStateAvailable();
      }

      notifications.start();
    };
  }

  /** Must hold applyLock, so they are told in the order the updates were applied. startRawListeners() tells them. */
  private void queueForRawListenersLocked(
      @NotNull Consumer<RawUpdateFeatureListener> update, @NotNull String source) {
    rawUpdateFeatureListeners.forEach((listener, raw) -> {
      if (!isStoreSource(source)) {
        raw.sent++;
      }

      raw.tasks.add(() -> update.accept(listener));
    });
  }

  /** Don't hold applyLock: a listener may be told here. */
  private void startRawListeners() {
    new ArrayList<>(rawUpdateFeatureListeners.values()).forEach(raw -> raw.tasks.start());
  }

  /**
   * feature-store.yaml repository_rules store-set-with-nothing-valid: what a store read that has entries, but not one
   * valid feature ([{}] or [null], say), is unreadable, not an empty set. It is not applied, and the features held stay.
   */
  private static boolean unreadableStoreSet(
      @NotNull List<io.featurehub.sse.model.FeatureState> states, @NotNull String source) {
    if (!isStoreSource(source) || states.isEmpty()) {
      return false;
    }

    for (io.featurehub.sse.model.FeatureState fs : states) {
      if (fs != null && fs.getKey() != null && fs.getVersion() != null && fs.getType() != null) {
        return false;
      }
    }

    log.warn("[featurehub-sdk] ignoring what {} read: it has {} entries and not one valid feature", source, states.size());
    return true;
  }

  /**
   * featurehub-protocol.yaml encoding.feature_state.required_fields: a feature without a key, a version or a type is
   * invalid and skipped.
   */
  private boolean validFeature(@Nullable io.featurehub.sse.model.FeatureState fs, @NotNull String source) {
    if (fs == null || fs.getKey() == null || fs.getVersion() == null || fs.getType() == null) {
      // only its key and version, and those only if valid: a damaged answer can have a URL in any field
      // (featurehub_edge.request_url.in_logs)
      log.warn("[featurehub-sdk] ignoring an invalid feature (no key, version or type) from {}: key {}, version {}",
        source, fs == null ? "none" : SafeLog.key(fs.getKey()), fs == null ? "none" : SafeLog.version(fs.getVersion()));
      return false;
    }

    return true;
  }

  private void broadcastNewFeatureStateAvailable() {
    newStateAvailableHandlers.forEach((handler) -> execute(() -> handler.callback.accept(this)));
  }

  protected void broadcastInitialStateToUsage(List<io.featurehub.sse.model.FeatureState> states) {
    if (!usageHandlers.isEmpty()) {
      final UsageFeaturesCollection uce = usageProvider.createUsageCollectionEvent();
      uce.setFeatureValues(
          states.stream()
              .map(
                  fs -> {
                    final EvaluatedFeature result =
                        getFeat(fs.getKey()).internalGetValue(null, false);
                    return result == null ? null : new FeatureHubUsageValue(result);
                  })
              .filter(Objects::nonNull)
              .collect(Collectors.toList()));
      recordUsageEvent(uce);
    }
  }

  @Override
  public @NotNull Applied applyFeature(
      @NotNull List<FeatureRolloutStrategy> strategies,
      @NotNull String key,
      @NotNull String featureValueId,
      @NotNull ClientContext cac) {
    return applyFeature.applyFeature(strategies, key, featureValueId, cac);
  }

  @Override
  public void execute(@NotNull Runnable command) {
    final List<Runnable> held = heldByThisThread.get();

    // the config is making a connection on this thread, holding its lock: run once it has let go
    if (held != null) {
      held.add(command);
      return;
    }

    if (!executor.isShutdown()) {
      executor.execute(command);
    }
  }

  // a connection being made, with what it reported once a newer one had been made
  private static final class Making {
    final long connection;
    final List<Runnable> held = new ArrayList<>();

    Making(long connection) {
      this.connection = connection;
    }
  }

  // the connections this thread is making, innermost first
  private final ThreadLocal<Deque<Making>> makingOnThisThread = new ThreadLocal<>();
  // every connection being made, by its number
  private final Map<Long, Making> beingMade = new ConcurrentHashMap<>();
  // the connection whose receiver is reporting on this thread (FeatureReceiver), null for none
  private final ThreadLocal<Long> reportingFor = new ThreadLocal<>();

  @Override
  public void makingConnection() {
    final long current;

    synchronized (stateLock) {
      current = connection;
    }

    Deque<Making> making = makingOnThisThread.get();

    if (making == null) {
      making = new ArrayDeque<>();
      makingOnThisThread.set(making);
    }

    final Making made = new Making(current);
    making.push(made);
    beingMade.put(current, made);
  }

  @Override
  public void madeConnection(boolean inUse) {
    final Deque<Making> making = makingOnThisThread.get();

    if (making == null || making.isEmpty()) {
      return;
    }

    final Making made = making.pop();

    if (making.isEmpty()) {
      makingOnThisThread.remove();
    }

    final List<Runnable> held;

    synchronized (made) {
      beingMade.remove(made.connection, made);
      held = new ArrayList<>(made.held);
    }

    if (held.isEmpty()) {
      return;
    }

    if (inUse) {
      // the newer connection is this same object: what it reported is its own
      held.forEach(Runnable::run);
    } else {
      log.debug("[featurehub-sdk] ignoring what a connection reported as it was made, as a newer one was made meanwhile");
    }
  }

  @Override
  public @NotNull FeatureReceiver receiverFor(@Nullable String contextHeader) {
    final long current;

    synchronized (stateLock) {
      current = connection;
    }

    return new FeatureReceiver(this, contextHeader, currentContext(contextHeader), current);
  }

  // a FeatureReceiver taken for the connection numbered forConnection reports: held back if that connection is still
  // being made and a newer one has been made (repository.connection_events.superseded)
  void reportFor(long forConnection, @NotNull Runnable report) {
    if (heldBack(beingMade.get(forConnection), () -> reportFor(forConnection, report))) {
      return;
    }

    final Long before = reportingFor.get();
    reportingFor.set(forConnection);

    try {
      report.run();
    } finally {
      if (before == null) {
        reportingFor.remove();
      } else {
        reportingFor.set(before);
      }
    }
  }

  /**
   * featurehub-protocol.yaml repository.connection_events.superseded, for a report made to the repository itself: true
   * if this thread is making a connection, and a newer one has been made meanwhile, so what is reported is the older
   * one's. If it is making none the report is taken as the current connection's. A report through a FeatureReceiver is
   * judged by the connection it was taken for ({@link #reportFor}), and a store's is not a connection's.
   */
  private boolean supersededReport(@NotNull String source, @NotNull Runnable report) {
    if (isStoreSource(source) || reportingFor.get() != null) {
      return false;
    }

    final Deque<Making> making = makingOnThisThread.get();
    return heldBack(making == null ? null : making.peek(), report);
  }

  // true if reporter is still being made, a newer connection has been made, and so report is held back until it is
  // known whether the older one is the same object as the newer one (see madeConnection)
  private boolean heldBack(@Nullable Making reporter, @NotNull Runnable report) {
    if (reporter == null) {
      return false;
    }

    synchronized (stateLock) {
      if (reporter.connection >= connection) {
        return false;
      }
    }

    synchronized (reporter) {
      // it has been made meanwhile: madeConnection has already decided
      if (beingMade.get(reporter.connection) != reporter) {
        return false;
      }

      reporter.held.add(report);
    }

    return true;
  }

  // what this thread runs while it makes a connection, and how deep that goes
  private final ThreadLocal<List<Runnable>> heldByThisThread = new ThreadLocal<>();
  private final ThreadLocal<int[]> holdDepth = ThreadLocal.withInitial(() -> new int[1]);

  /**
   * The config is about to make a connection holding its own lock: what this thread would run meanwhile (listeners,
   * with an executor that runs them on the caller's thread) waits for {@link #releaseListeners()}, so no listener is
   * called with that lock held (featurehub-protocol.yaml repository.connection_events.no_locks).
   */
  @Override
  public void holdListeners() {
    if (holdDepth.get()[0]++ == 0) {
      heldByThisThread.set(new ArrayList<>());
    }
  }

  /** Runs what {@link #holdListeners()} held, once the outermost hold on this thread ends. Hold no lock. */
  @Override
  public void releaseListeners() {
    final int[] depth = holdDepth.get();

    if (depth[0] == 0 || --depth[0] > 0) {
      return;
    }

    final List<Runnable> held = heldByThisThread.get();
    heldByThisThread.remove();
    holdDepth.remove();

    if (held != null) {
      held.forEach(this::execute);
    }
  }

  @Override
  public ExecutorService getExecutor() {
    return executor;
  }

  @Override
  public @NotNull JavascriptObjectMapper getJsonObjectMapper() {
    return jsonConfigObjectMapper;
  }

  @Override
  public void close() {
    log.info("featurehub repository closing");
    closeListeners();
    features.clear();

    // the features are cleared: Ready goes to Stale then NotReady, never straight to NotReady. They are told after
    // any change still waiting to be told, so the last a listener hears is NotReady
    synchronized (stateLock) {
      readiness = Readiness.NotReady;

      // the listeners now, as they are cleared below. Each is told from what it last heard, not from what readiness
      // was: a Stale still waiting to be told is dropped, as it is no longer true, so one that last heard Ready is
      // told Stale here
      final List<Callback<Readiness>> listeners = new ArrayList<>(readinessListeners);
      notifications.add(() -> listeners.forEach(rl -> {
        if (rl.lastTold == Readiness.Ready) {
          tellReadiness(rl, Readiness.Stale);
        }

        if (rl.lastTold != null && rl.lastTold != Readiness.NotReady) {
          tellReadiness(rl, Readiness.NotReady);
        }
      }));
    }

    // told before close returns, unless a listener is slow: it then hears them on the thread telling it
    notifications.finish(CLOSE_WAIT_MS);
    readinessListeners.clear();
    connectionEventListeners.clear();

    executor.shutdownNow();

    log.info("featurehub repository closed");
  }

  private void closeListeners() {
    extendedFeatureValueInterceptors.forEach(ExtendedFeatureValueInterceptor::close);
    new ArrayList<>(rawUpdateFeatureListeners.keySet()).forEach(RawUpdateFeatureListener::close);
  }

  /**
   * The config that made this repository has closed: its stores and interceptors are closed and its threads stopped.
   * The features are kept, so requests still finishing with a context they already have don't see them change.
   */
  void configClosed() {
    closeListeners();
    executor.shutdownNow();
  }

  @Override
  public @NotNull RepositoryEventHandler addReadinessListener(@NotNull Consumer<Readiness> rl) {
    final Callback<Readiness> callback;

    synchronized (stateLock) {
      callback = new Callback<>(readinessListeners, rl);
      final Callback<Readiness> told = callback;
      final Readiness current = readiness;
      // let it know what the current state is, if it still is when its turn comes: if not, the change is told next
      notifications.add(() -> {
        if (readiness == current) {
          tellReadiness(told, current);
        }
      });
    }

    notifications.start();

    return callback;
  }

  /**
   * Tells the listeners, in one task so they keep their order: the readiness change first (if any), then the
   * connection event (if any), so a listener told the event can rely on readiness having already changed
   * (featurehub-protocol.yaml repository.connection_events.order). Must hold stateLock; notifications.start() tells
   * them, once it has been released.
   */
  private void queueBroadcastLocked(@Nullable Readiness changedTo, @Nullable ConnectionEvent event) {
    if (changedTo == null && event == null) {
      return;
    }

    log.trace("broadcasting readiness {} and connection event {}", changedTo, event);

    final long about = connection;

    // each listener is told, one after another, only if it is still true when its turn comes: one of them may have
    // replaced the connection, and one told after a connection was replaced, of what was applied before it, is told
    // nothing the repository no longer is (featurehub-protocol.yaml repository.connection_events.still_true,
    // transport.replaced_connection.nothing_from_the_old_one). A change that replaced it is told next
    notifications.add(() -> {
      // told only if still true: a listener told after a connection was replaced, of what was applied before it, is
      // told nothing the repository no longer is (featurehub-protocol.yaml
      // transport.replaced_connection.nothing_from_the_old_one). The change that replaced it is told next
      if (changedTo != null) {
        // checked for each listener, as one may change readiness when it is told (repository.connection_events
        // .still_true)
        readinessListeners.forEach(rl -> {
          if (readiness == changedTo) {
            tellReadiness(rl, changedTo);
          }
        });
      }

      if (event != null) {
        connectionEventListeners.forEach(cl -> tellIfStillTrue(cl.callback, event, about));
      }
    });
  }

  private void tellReadiness(@NotNull Callback<Readiness> listener, @NotNull Readiness value) {
    listener.lastTold = value;
    tell(listener.callback, value);
  }

  private void tellIfStillTrue(@NotNull Consumer<ConnectionEvent> listener, @NotNull ConnectionEvent event,
                               long about) {
    // still set, and for the connection it was told about
    final boolean stillTrue = event == ConnectionEvent.ConnectionFailed ? connectionFailed && failedFor == about :
      event != ConnectionEvent.EnvironmentStale || (environmentStale && staleFor == about);

    if (stillTrue) {
      tell(listener, event);
    }
  }

  /**
   * Another connection has been made in place of the last (featurehub-protocol.yaml
   * transport.replaced_connection.starts_afresh): one that had stopped for good is no longer, so connection_failed and
   * environment_stale are cleared and Failed becomes NotReady. The features held stay in use, and readiness stays Stale
   * until the new connection's full set makes it Ready. Connection events queued about the old one are not told.
   */
  @Override
  public void connectionReplaced() {
    synchronized (stateLock) {
      // what the new connection reported as it was made is its own, and stays
      final boolean failedBefore = connectionFailed && failedFor < connection;
      final boolean staleBefore = environmentStale && staleFor < connection;

      if (failedBefore || staleBefore) {
        log.debug("[featurehub-sdk] a new connection replaces the one that stopped, so it is no longer stopped");
        final boolean wasFailed = failedBefore && readiness == Readiness.Failed;

        if (failedBefore) {
          connectionFailed = false;
        }

        if (staleBefore) {
          environmentStale = false;
        }

        // features a store brought since the connection failed are held: Stale until the new connection's arrive
        // (featurehub-protocol.yaml transport.replaced_connection.starts_afresh)
        queueBroadcastLocked(wasFailed ? changeReadinessLocked(hasReceivedInitialState ? Readiness.Stale :
          Readiness.NotReady) : null, null);
      }
    }

    notifications.start();
  }

  /**
   * A connection is about to be made in place of the last: what it reports from now on, as it is made too, is its own,
   * and {@link #connectionReplaced()} leaves it set. Connection events queued about the old one are not told once it
   * has been replaced.
   */
  @Override
  public void connectionReplacing() {
    synchronized (stateLock) {
      connection++;
    }

    // the new connection has answered nothing yet
    sourceAnswered = false;
  }

  @Override
  public boolean sourceAnsweredContext() {
    return sourceAnswered;
  }

  // a listener that throws is logged, and the others are still told
  private <T> void tell(@NotNull Consumer<T> listener, @NotNull T value) {
    try {
      listener.accept(value);
    } catch (Exception e) {
      // the application's own error is logged as it is, but not what it was told, which can hold a feature's value
      log.error("[featurehub-sdk] a listener failed", e);
    }
  }

  @Override
  public void deleteFeature(
      @NotNull io.featurehub.sse.model.FeatureState readValue, @NotNull String source) {
    log.trace("received delete feature {} from {}", SafeLog.key(readValue.getKey()), source);

    if (supersededReport(source, () -> deleteFeature(readValue, source))) {
      return;
    }

    // only one of them is needed
    if (readValue.getKey() == null && readValue.getId() == null) {
      return;
    }

    FeatureStateBase<?> holder;

    synchronized (applyLock) {
      // by id when the event has one, so a late delete of an old id leaves a feature made again with the same key;
      // by key otherwise, or when the feature held under the key has no id to compare
      holder = readValue.getId() == null ? null : featuresById.get(readValue.getId());

      if (awaitingContextSet && hasReceivedInitialState) {
        // the previous context's features are served until the new context's full set replaces them
        // (repository.update_rule_new_context.until_then)
        holder = null;
      } else if (holder == null && readValue.getKey() != null) {
        final FeatureStateBase<?> byKey = features.get(readValue.getKey());

        if (byKey != null && (readValue.getId() == null || byKey.feature.fs == null || byKey.feature.fs.getId() == null)) {
          holder = byKey;
        }
      }

      if (holder != null) {
        removeFeature(holder, holder.feature.fs);
      }

      queueForRawListenersLocked(l -> l.deleteFeature(readValue, source), source);
    }

    final boolean removed = holder != null;

    afterApply(() -> {
      if (removed) {
        broadcastNewFeatureStateAvailable();
      }

      startRawListeners();
    });
  }

  private void removeFeature(@NotNull FeatureStateBase<?> holder, @Nullable io.featurehub.sse.model.FeatureState held) {
    features.remove(holder.feature.key, holder);
    emptyHolder(holder, held);
  }

  /** Its key holds nothing now, and its listeners are told. */
  private void emptyHolder(@NotNull FeatureStateBase<?> holder, @Nullable io.featurehub.sse.model.FeatureState held) {
    // only if the id is still this key's: a renamed feature's id belongs to its new key
    if (held != null && held.getId() != null) {
      featuresById.remove(held.getId(), holder);
    }

    holder.setFeatureState(null);
    broadcastFeatureUpdatedListeners(holder);
  }

  @Override
  public @NotNull List<FeatureState<?>> getAllFeatures() {
    return new ArrayList<>(features.values());
  }

  @Override
  public @NotNull Set<String> getFeatureKeys() {
    return features.keySet();
  }

  @Override
  public @NotNull FeatureState<?> feature(String key) {
    return getFeat(key);
  }

  @Override
  public @NotNull <K> FeatureState<K> feature(String key, Class<K> clazz) {
    return getFeat(key, clazz);
  }

  @Override
  public boolean updateFeature(
      @NotNull io.featurehub.sse.model.FeatureState featureState, @NotNull String source) {
    return updateFeature(featureState, false, source);
  }

  @Override
  public boolean updateFeature(
      @NotNull io.featurehub.sse.model.FeatureState featureState,
      boolean force,
      @NotNull String source) {
    log.trace("received update feature {} from {}", SafeLog.key(featureState.getKey()), source);

    if (!validFeature(featureState, source)) {
      return false;
    }

    if (supersededReport(source, () -> updateFeature(featureState, force, source))) {
      return false;
    }

    final boolean changed;

    synchronized (applyLock) {
      // until the new context's full set, the previous context's features are served (update_rule_new_context.until_then)
      changed = !(awaitingContextSet && hasReceivedInitialState)
        && !(!force && sourceSetForContext && isStoreSource(source) && outOfDateCopyOf(featureState) != null)
        && updateFeatureInternal(featureState, force, false, source);
      queueForRawListenersLocked(l -> l.updateFeature(featureState, source), source);
    }

    afterApply(() -> {
      startRawListeners();

      if (changed && hasReceivedInitialState) {
        broadcastNewFeatureStateAvailable();
      }
    });

    return changed;
  }

  /**
   * featurehub-protocol.yaml repository.update_rule_other_feature: a set can hold a key twice with different ids (from
   * several API keys' environments). Applied in turn, each would replace the other on every poll, so one is taken for
   * each key: from the source the highest version, and the last of those with the same version; from a store, whose
   * set is one environment's, the last in the array, as a store appends the one made again. A key with a feature that
   * has no id is left to the update rule.
   */
  private static List<io.featurehub.sse.model.FeatureState> oneForEachKey(
      List<io.featurehub.sse.model.FeatureState> states, boolean fromSource) {
    final Map<String, io.featurehub.sse.model.FeatureState> chosen = new HashMap<>();
    final Set<String> twice = new HashSet<>();
    final Set<String> withoutId = new HashSet<>();

    for (io.featurehub.sse.model.FeatureState fs : states) {
      if (fs == null || fs.getKey() == null) {
        continue;
      }

      if (fs.getId() == null) {
        withoutId.add(fs.getKey());
      }

      final io.featurehub.sse.model.FeatureState other = chosen.get(fs.getKey());

      if (other == null) {
        chosen.put(fs.getKey(), fs);
      } else {
        twice.add(fs.getKey());
        final long version = fs.getVersion() == null ? -1 : fs.getVersion();
        final long otherVersion = other.getVersion() == null ? -1 : other.getVersion();

        if (!fromSource || version >= otherVersion) {
          chosen.put(fs.getKey(), fs);
        }
      }
    }

    if (twice.isEmpty()) {
      return states;
    }

    final List<io.featurehub.sse.model.FeatureState> result = new ArrayList<>(states.size());

    for (io.featurehub.sse.model.FeatureState fs : states) {
      if (fs == null || fs.getKey() == null || !twice.contains(fs.getKey()) || withoutId.contains(fs.getKey())
          || chosen.get(fs.getKey()) == fs) {
        result.add(fs);
      }
    }

    return result;
  }

  private boolean updateFeatureInternal(
      @NotNull io.featurehub.sse.model.FeatureState featureState,
      boolean force,
      boolean fullSetFromSource,
      @NotNull String source) {
    // featurehub-protocol.yaml repository.renamed_feature: a feature is its id, and its key can change. FeatureHub
    // renames without a new version, so only a lower version (a late update from before the rename) is rejected: a
    // different key counts as a difference. A full set from the source is applied whatever the keys were.
    FeatureStateBase<?> renamedFrom = null;

    if (featureState.getId() != null) {
      final FeatureStateBase<?> byId = featuresById.get(featureState.getId());

      if (byId != null && byId.feature.fs != null && !featureState.getKey().equals(byId.feature.key)) {
        if (!force && !fullSetFromSource && versionOf(byId.feature.fs) > versionOf(featureState)) {
          return false;
        }

        renamedFrom = byId;
      }
    }

    FeatureStateBase<?> holder = features.get(featureState.getKey());
    if (holder == null) {
      holder = new FeatureStateBase<>(this, featureState.getKey());

      features.put(featureState.getKey(), holder);
    } else if (holder.feature.fs != null && !force) {
      // featurehub-protocol.yaml repository.update_rule: reject it if the held one has a higher version, or the same
      // version and the same value, v, lock, id, type and strategies. A server evaluated feature changes its value (and v) without a
      // version change when the context changes, and a stored or local feature may differ in id or type.
      final io.featurehub.sse.model.FeatureState held = holder.feature.fs;
      long existingVersion = held.getVersion() == null ? -1 : held.getVersion();
      long newVersion = featureState.getVersion() == null ? -1 : featureState.getVersion();
      // featurehub-protocol.yaml repository.update_rule_other_feature: a feature's id never changes, so in a full set
      // from the source one with the key and another id is another feature (the held one was deleted and made again),
      // which replaces it whatever the versions. A store's set may be out of date, and a single feature may be a late
      // update to the old one, so for those the update rule applies.
      final boolean otherFeature = fullSetFromSource && held.getId() != null && featureState.getId() != null
          && !held.getId().equals(featureState.getId());
      if ((existingVersion > newVersion && !otherFeature)
          || (newVersion == existingVersion
              && !FeatureStateUtils.changed(held.getValue(), featureState.getValue())
              && Objects.equals(held.getV(), featureState.getV())
              && Objects.equals(held.getL(), featureState.getL())
              && Objects.equals(held.getId(), featureState.getId())
              && held.getType() == featureState.getType()
              && FeatureStateUtils.sameStrategies(held.getStrategies(), featureState.getStrategies()))) {
        return false;
      }

      if (held.getId() != null && !held.getId().equals(featureState.getId())) {
        featuresById.remove(held.getId(), holder);
      }
    }

    if (renamedFrom != null) {
      // the old key holds nothing now, but its holder stays, as for a key code has only asked for: another feature can
      // be given the key, in this set even, and code holding the key, and its listeners, then have that one
      // (repository.renamed_feature.code_holding_the_keys)
      emptyHolder(renamedFrom, renamedFrom.feature.fs);
    }

    holder.setFeatureState(featureState);
    if (featureState.getId() != null) {
      featuresById.put(featureState.getId(), holder);
    }

    if (hasReceivedInitialState) {
      broadcastFeatureUpdatedListeners(holder);
    }

    return true;
  }

  /**
   * repository.out_of_date_store: a store's feature whose id is held with another key at the version held or a lower
   * one (key_in_use), or at the same version with another type, once FeatureHub has sent a full set for the current
   * context. Must hold applyLock.
   *
   * @return the holder of the feature it is an out of date copy of, or null
   */
  private @Nullable FeatureStateBase<?> outOfDateCopyOf(@NotNull io.featurehub.sse.model.FeatureState fs) {
    if (fs.getId() == null || fs.getKey() == null) {
      return null;
    }

    final FeatureStateBase<?> holder = featuresById.get(fs.getId());
    final io.featurehub.sse.model.FeatureState held = holder == null ? null : holder.feature.fs;

    if (held == null) {
      return null;
    }

    if (!holder.feature.key.equals(fs.getKey())) {
      return versionOf(fs) <= versionOf(held) ? holder : null;
    }

    return versionOf(held) == versionOf(fs) && held.getType() != fs.getType() ? holder : null;
  }

  private static long versionOf(@NotNull io.featurehub.sse.model.FeatureState fs) {
    return fs.getVersion() == null ? -1 : fs.getVersion();
  }

  @NotNull
  public FeatureStateBase<?> getFeat(@NotNull String key) {
    return getFeat(key, Boolean.class);
  }

  @Override
  @NotNull
  public FeatureStateBase<?> getFeat(@NotNull Feature key) {
    return getFeat(key.name(), Boolean.class);
  }

  @Override
  @SuppressWarnings("unchecked") // it is all fake anyway
  @NotNull
  public <K> FeatureStateBase<K> getFeat(@NotNull String key, @NotNull Class<K> clazz) {
    return (FeatureStateBase<K>)
        features.computeIfAbsent(
            key,
            key1 -> {
              if (hasReceivedInitialState) {
                log.warn(
                    "FeatureHub error: application requesting use of invalid key after initialization: `{}`",
                    key1);
              }

              return new FeatureStateBase<K>(this, key);
            });
  }

  private void broadcastFeatureUpdatedListeners(@NotNull FeatureState<?> fs) {
    featureUpdateHandlers.forEach((handler) -> execute(() -> handler.callback.accept(fs)));
  }

  @Override
  public void recordUsageEvent(@NotNull UsageEvent event) {
    usageHandlers.forEach(handler -> handler.callback.accept(event));
  }

  @Override
  public void readNotHeld(@NotNull String key) {
    final Runnable handler = readNotHeldHandler;

    if (handler != null) {
      try {
        handler.run();
      } catch (RuntimeException e) {
        log.warn("[featurehub-sdk] failed to ask for features on reading {}: {}", SafeLog.key(key), SafeLog.error(e));
      }
    }
  }

  @Override
  public void onReadNotHeld(@Nullable Runnable handler) {
    readNotHeldHandler = handler;
  }

  @Override
  public void repositoryEmpty() {
    updateFeatures(new ArrayList<>(), "empty");
  }

  @Override
  public void used(
      EvaluatedFeature value,
      @Nullable Map<String, List<String>> attributes,
      String usageUserKey) {

    recordUsageEvent(
        usageProvider.createUsageFeature(
            new FeatureHubUsageValue(value), attributes, usageUserKey));
  }

  @Override
  public @Nullable ExtendedFeatureValueInterceptor.ValueMatch findIntercept(
      @NotNull String key, io.featurehub.sse.model.@Nullable FeatureState featureState) {
    final ExtendedFeatureValueInterceptor.ValueMatch matched =
        extendedFeatureValueInterceptors.stream()
            .map(
                fv -> {
                  return fv.getValue(key, this, featureState);
                })
            .filter(Objects::nonNull)
            .filter(r -> r.matched)
            .findFirst()
            .orElse(new ExtendedFeatureValueInterceptor.ValueMatch(false, null));

    if (matched.matched) {
      return matched;
    }

    return ExtendedFeatureValueInterceptor.ValueMatch.fromOld(
        findIntercept(featureState != null && Boolean.TRUE.equals(featureState.getL()), key));
  }

  @Override
  public FeatureValueInterceptor.ValueMatch findIntercept(boolean locked, @NotNull String key) {
    return featureValueInterceptors.stream()
        .filter(vi -> !locked || vi.allowLockOverride)
        .map(
            vi -> {
              FeatureValueInterceptor.ValueMatch vm = vi.interceptor.getValue(key);
              if (vm != null && vm.matched) {
                return vm;
              } else {
                return null;
              }
            })
        .filter(Objects::nonNull)
        .findFirst()
        .orElse(null);
  }

  @Override
  public @NotNull UsageProvider getUsageProvider() {
    return usageProvider;
  }
}
