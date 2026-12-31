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
  // the connection it was taken for, -1 if not known
  private final long connection;

  FeatureReceiver(@NotNull InternalFeatureRepository repository, @Nullable String contextHeader, long context) {
    this(repository, contextHeader, context, -1);
  }

  FeatureReceiver(@NotNull InternalFeatureRepository repository, @Nullable String contextHeader, long context,
                  long connection) {
    this.repository = repository;
    this.contextHeader = contextHeader;
    this.context = context;
    this.connection = connection;
  }

  // what it reports is its connection's: one replaced while it is still being made is ignored
  // (featurehub-protocol.yaml repository.connection_events.superseded)
  private boolean apply(@NotNull Runnable report) {
    if (connection >= 0 && repository instanceof ClientFeatureRepository) {
      final boolean[] applied = new boolean[1];
      ((ClientFeatureRepository) repository).reportFor(connection,
        () -> applied[0] = repository.applyForContext(context, report));
      return applied[0];
    }

    return repository.applyForContext(context, report);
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
    return apply(() -> repository.updateFeatures(features, source));
  }

  /** One feature. @return false if it was ignored, as the context has changed */
  public boolean updateFeature(@NotNull FeatureState feature, @NotNull String source) {
    return apply(() -> repository.updateFeature(feature, source));
  }

  /** A deleted feature. @return false if it was ignored, as the context has changed */
  public boolean deleteFeature(@NotNull FeatureState feature, @NotNull String source) {
    return apply(() -> repository.deleteFeature(feature, source));
  }

  /**
   * A state, such as {@link SSEResultState#FAILURE} when FeatureHub rejects the request for good.
   *
   * @return false if it was ignored, as the context has changed
   */
  public boolean notify(@NotNull SSEResultState state, @NotNull String source) {
    return apply(() -> repository.notify(state, source));
  }

  /** FeatureHub says the environment is stale. @return false if it was ignored, as the context has changed */
  public boolean markEnvironmentStale() {
    return apply(repository::markEnvironmentStale);
  }
}
