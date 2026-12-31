package io.featurehub.client;

import io.featurehub.client.usage.UsageEvent;
import io.featurehub.client.usage.UsageProvider;
import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.sse.model.FeatureRolloutStrategy;
import io.featurehub.sse.model.FeatureState;
import io.featurehub.sse.model.SSEResultState;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.LongFunction;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public interface InternalFeatureRepository extends FeatureRepository {

  /*
   * Any incoming state changes from a multi-varied set of possible data. This comes
   * from SSE.
   */
  default void notify(@NotNull SSEResultState state) { notify(state, "unknown"); }
  void notify(@NotNull SSEResultState state, @NotNull String source);

  /**
   * Indicate the feature states have updated and if their versions have
   * updated or no versions exist, update the repository.
   *
   * @param features - the features
   */
  default void updateFeatures(@NotNull List<FeatureState> features) { updateFeatures(features, "unknown"); }
  void updateFeatures(@NotNull List<FeatureState> features, @NotNull String source);
  /**
   * Update the feature states and force them to be updated, ignoring their version numbers.
   * This still may not cause events to be triggered as event triggers are done on actual value changes.
   *
   * @param features - the list of feature states
   * @param force  - whether we should force the states to change
   */
  default void updateFeatures(@NotNull List<FeatureState> features, boolean force) { updateFeatures(features, force, "unknown"); }
  void updateFeatures(@NotNull List<FeatureState> features, boolean force, @NotNull String source);

  /**
   * A full set from a store that follows this repository's updates (feature-store.yaml
   * redis_store.refresh_must_not_replace_newer). No other update is applied between the store deciding on its features
   * and their being applied, so the store can leave them out if FeatureHub has sent something they would undo.
   *
   * @param store - the store, as it was given to registerRawUpdateFeatureListener
   * @param features - given how many updates have been sent to the store that are not from a store, including any it
   *                 has not been told of yet (-1 if that isn't known); returns the full set, or null to change nothing.
   *                 It must not wait for another update.
   * @param source - the store's own source
   * @return whether there was a set to apply
   */
  default boolean updateFeaturesFromStore(@NotNull RawUpdateFeatureListener store,
                                          @NotNull LongFunction<@Nullable List<FeatureState>> features,
                                          @NotNull String source) {
    final List<FeatureState> set = features.apply(-1);

    if (set == null) {
      return false;
    }

    updateFeatures(set, source);
    return true;
  }

  default boolean updateFeature(@NotNull FeatureState feature) { return updateFeature(feature, "unknown"); }
  boolean updateFeature(@NotNull FeatureState feature, @NotNull String source);
  default boolean updateFeature(@NotNull FeatureState feature, boolean force) { return updateFeature(feature, force, "unknown"); }
  boolean updateFeature(@NotNull FeatureState feature, boolean force, @NotNull String source);
  default void deleteFeature(@NotNull FeatureState feature) { deleteFeature(feature, "unknown"); }
  void deleteFeature(@NotNull FeatureState feature, @NotNull String source);

  @Deprecated
  @Nullable FeatureValueInterceptor.ValueMatch findIntercept(boolean locked, @NotNull String key);
  // findIntercept here will never return null, but a false match with a null value
  @NotNull ExtendedFeatureValueInterceptor.ValueMatch findIntercept(@NotNull String key, @Nullable FeatureState featureState);

  @NotNull Applied applyFeature(@NotNull List<FeatureRolloutStrategy> strategies, @NotNull String key, @NotNull String featureValueId,
                                @NotNull ClientContext cac);

  void execute(@NotNull Runnable command);
  ExecutorService getExecutor();

  @NotNull JavascriptObjectMapper getJsonObjectMapper();

  /**
   * A server evaluated context change is in progress: the features held are the previous context's, so readiness goes
   * from Ready to Stale (never NotReady, the old features are still held and evaluated) until the new context's full
   * set arrives (featurehub-protocol.yaml repository.readiness).
   */
  void contextChanging();

  /**
   * Another connection has been made in place of the last (featurehub-protocol.yaml
   * transport.replaced_connection.starts_afresh): if that had stopped for good, this one is not, so connection_failed
   * and environment_stale are cleared, and Failed becomes NotReady.
   */
  default void connectionReplaced() {
  }

  /**
   * A connection is about to be made in place of the last: what it reports as it is made is its own, and
   * {@link #connectionReplaced()} does not clear it.
   */
  default void connectionReplacing() {
  }

  /**
   * The config is about to ask for a connection on this thread. What is reported on this thread while it is made, once
   * a newer connection has been made meanwhile (the provider of connections can make one), is held back
   * (featurehub-protocol.yaml repository.connection_events.superseded). Calls nest, each ended by
   * {@link #madeConnection(boolean)}.
   */
  default void makingConnection() {
  }

  /**
   * The connection {@link #makingConnection()} started has been made, or could not be. What it reported that was held
   * back is applied if it is the connection in use (the same object as the newer one), and ignored if not.
   */
  default void madeConnection(boolean inUse) {
  }

  /**
   * The config is about to make a connection while holding its own lock: what this thread would run meanwhile (a
   * listener, say) waits until {@link #releaseListeners()}. Calls nest.
   */
  default void holdListeners() {
  }

  /**
   * @return true once the source (not a store) has sent a full set for the current context on the current
   * connection: asking for the same context again needs nothing (featurehub-protocol.yaml
   * polling_transport.context_changed.same_context)
   */
  default boolean sourceAnsweredContext() {
    return false;
  }

  /** Runs what {@link #holdListeners()} held, once the outermost hold on this thread ends. Hold no lock. */
  default void releaseListeners() {
  }

  /**
   * The context the SDK now asks for (its x-featurehub header, null for none), recorded before any transport is told of
   * it. From then on {@link #applyForContext} applies only what belongs to it (featurehub-protocol.yaml
   * transport.context_of_features). Each change counts on its own: after a change from a to b and back to a, what was
   * asked for the first a is still for an earlier context (changed_back). Recording the context already recorded is
   * not a change.
   *
   * @return the change of context it now is, to give to {@link #applyForContext}
   */
  default long currentContext(@Nullable String contextHeader) {
    return 0;
  }

  /**
   * Runs apply, which notifies this repository, only if context is still the change of context
   * {@link #currentContext} returned. The check and applying are one step: the context can't change in between.
   * Listeners are told once it is done.
   *
   * @return false if the context has moved on, so nothing was applied
   */
  default boolean applyForContext(long context, @NotNull Runnable apply) {
    apply.run();
    return true;
  }

  /**
   * What a transport that is sent the context (an {@link EdgeService} given contextChange) notifies through, for the
   * context its request or connection is for: anything it brings once the context has changed is ignored
   * (featurehub-protocol.yaml transport.context_of_features).
   */
  default @NotNull FeatureReceiver receiverFor(@Nullable String contextHeader) {
    return new FeatureReceiver(this, contextHeader, currentContext(contextHeader));
  }

  /**
   * @deprecated use {@link #contextChanging()}, readiness now goes to Stale rather than NotReady
   */
  @Deprecated
  default void repositoryNotReady() {
    contextChanging();
  }

  /**
   * FeatureHub says the environment is stale and will send no further updates (a 236 when polling, edge.stale when
   * streaming), after the last features (featurehub-protocol.yaml repository.environment_stale).
   */
  void markEnvironmentStale();

  void close();

  @NotNull Readiness getReadiness();

  @NotNull FeatureStateBase<?> getFeat(@NotNull String key);
  @NotNull FeatureStateBase<?> getFeat(@NotNull Feature key);
  @NotNull <K> FeatureStateBase<K> getFeat(@NotNull String key, @NotNull Class<K> clazz);

  void recordUsageEvent(@NotNull UsageEvent event);

  /**
   * A feature that isn't held has been read (featurehub-protocol.yaml passive_polling.awaiting_features): a passive
   * client asks for a refresh, as a read of a held feature does through its usage event.
   */
  default void readNotHeld(@NotNull String key) {}

  /** What {@link #readNotHeld} calls: one only, replacing any other. Null for none. */
  default void onReadNotHeld(@Nullable Runnable handler) {}

  /**
   * Repository is empty, there are no features but repository is ready.
   */
  void repositoryEmpty();

  void used(EvaluatedFeature value,
            @Nullable Map<String, @Nullable List<String>> attributes,
            @Nullable String usageUserKey);

  @NotNull UsageProvider getUsageProvider();
}
