package io.featurehub.client;

import io.featurehub.sse.model.FeatureState;
import io.featurehub.sse.model.SSEResultState;
import java.util.List;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * What a transport you write yourself (an {@link EdgeService} given to
 * {@link FeatureHubConfig#setEdgeService}) notifies the repository through when it is sent the context
 * (featurehub-protocol.yaml transport.context_of_features). Take one for each request or connection, from
 * {@link InternalFeatureRepository#receiverFor} with the header given to {@link EdgeService#contextChange}: once the
 * context has changed, everything it is given is ignored, so features fetched for an earlier context are never taken
 * for the new one's. Checking and applying are one step, whatever thread calls it.
 * <p>
 * Notifying the repository directly still works, and counts as for the current context: that is fine for a transport
 * that is never sent the context.
 */
public final class FeatureReceiver {
  @NotNull private final InternalFeatureRepository repository;
  @Nullable private final String contextHeader;
  private final long context;

  FeatureReceiver(@NotNull InternalFeatureRepository repository, @Nullable String contextHeader, long context) {
    this.repository = repository;
    this.contextHeader = contextHeader;
    this.context = context;
  }

  /** @return the context's x-featurehub header this receiver is for, null for none */
  public @Nullable String getContextHeader() {
    return contextHeader;
  }

  /** @return true if the context is still this receiver's */
  public boolean isCurrent() {
    return repository.applyForContext(context, () -> { });
  }

  /** A full set. @return false if it was ignored, as the context has changed */
  public boolean updateFeatures(@NotNull List<FeatureState> features, @NotNull String source) {
    return repository.applyForContext(context, () -> repository.updateFeatures(features, source));
  }

  /** One feature. @return false if it was ignored, as the context has changed */
  public boolean updateFeature(@NotNull FeatureState feature, @NotNull String source) {
    return repository.applyForContext(context, () -> repository.updateFeature(feature, source));
  }

  /** A deleted feature. @return false if it was ignored, as the context has changed */
  public boolean deleteFeature(@NotNull FeatureState feature, @NotNull String source) {
    return repository.applyForContext(context, () -> repository.deleteFeature(feature, source));
  }

  /**
   * A state, such as {@link SSEResultState#FAILURE} when FeatureHub rejects the request for good.
   *
   * @return false if it was ignored, as the context has changed
   */
  public boolean notify(@NotNull SSEResultState state, @NotNull String source) {
    return repository.applyForContext(context, () -> repository.notify(state, source));
  }

  /** FeatureHub says the environment is stale. @return false if it was ignored, as the context has changed */
  public boolean markEnvironmentStale() {
    return repository.applyForContext(context, repository::markEnvironmentStale);
  }
}
