package io.featurehub.client;

import io.featurehub.sse.model.FeatureStateUpdate;
import org.jetbrains.annotations.NotNull;

/**
 * The feature updater (featurehub-protocol.yaml featurehub_edge.feature_updates): changes a feature's value or lock
 * in an environment through Edge, with that environment's API key, for tests and test tools. It changes nothing
 * locally: the change reaches every client, this one's included, through their usual polling or streaming. It never
 * throws for an HTTP status or a network error, and never retries by itself.
 *
 * Implementations return a {@link FeatureUpdateResult}, which says which outcome Edge answered.
 */
public interface TestApi {
  @NotNull TestApiResult setFeatureState(String apiKey, @NotNull String featureKey,
                              @NotNull FeatureStateUpdate featureStateUpdate);
  @NotNull TestApiResult setFeatureState(@NotNull String featureKey,
                              @NotNull FeatureStateUpdate featureStateUpdate);

  /**
   * As {@link #setFeatureState(String, FeatureStateUpdate)}, with the outcome.
   */
  default @NotNull FeatureUpdateResult updateFeature(@NotNull String featureKey,
                                                     @NotNull FeatureStateUpdate featureStateUpdate) {
    final TestApiResult result = setFeatureState(featureKey, featureStateUpdate);
    return result instanceof FeatureUpdateResult ? (FeatureUpdateResult) result :
      FeatureUpdateResult.fromStatus(result.getCode(), null);
  }

  void close();
}
