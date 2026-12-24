package io.featurehub.client;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ServerEvalFeatureContext extends BaseClientContext {
  private static final Logger log = LoggerFactory.getLogger(ServerEvalFeatureContext.class);
  /**
   * The longest build() waits for a changed context's features, whatever the transport. Features that arrive later
   * are still used (featurehub-protocol.yaml providers.context_change.single_context.used_directly.limit).
   */
  public static final long CONTEXT_CHANGE_LIMIT_MS = 10_000L;
  private String xHeader;
  private final RepositoryEventHandler newFeatureStateHandler;
  private final RepositoryEventHandler featureUpdatedHandler;


  public ServerEvalFeatureContext(InternalFeatureRepository repository,
                                  EdgeService edgeService) {
    super(repository, edgeService);

    newFeatureStateHandler = repository.registerNewFeatureStateAvailable((fr) -> {
      recordRelativeValuesForUser();
    });

    featureUpdatedHandler = repository.registerFeatureUpdateAvailable((fs) -> {
      recordFeatureChangedForUser((FeatureStateBase<?>)fs);
    });
  }

  /**
   * @return how long build() waits for a changed context's features. Overridden only by tests.
   */
  protected long contextChangeLimitMs() {
    return CONTEXT_CHANGE_LIMIT_MS;
  }

  @Override
  public void close() {
    super.close();

    newFeatureStateHandler.cancel();
    featureUpdatedHandler.cancel();
  }

  @Override
  public Future<ClientContext> build() {
    String newHeader = FeatureStateUtils.generateXFeatureHubHeaderFromMap(attributes);
    final String contextSha = FeatureStateUtils.contextSha(newHeader);
    // before anything is told of the change: a client that sends the attributes themselves builds its request from them
    edgeService.contextAttributes(attributes);

    if (newHeader != null || xHeader != null) {
      if ((newHeader != null && xHeader == null) || newHeader == null || !newHeader.equals(xHeader)) {
        xHeader = newHeader;
        // first, so anything a request for the old context brings from now on is ignored
        // (featurehub-protocol.yaml transport.context_of_features)
        repository.currentContext(newHeader);

        // once the connection has stopped for good nothing can be fetched, so the context is only recorded
        // (featurehub-protocol.yaml providers.context_change)
        if (!repository.isConnectionFailed() && !repository.isEnvironmentStale()) {
          // the connection first, so an answer for the old context that arrives now is ignored rather than making
          // the repository Ready again with the old context's features
          edgeService.contextChanging(newHeader, contextSha);
          repository.contextChanging();
        }
      }
    }

    Future<?> change = edgeService.contextChange(newHeader, contextSha);

    xHeader = newHeader;

    // the config has closed: there is nothing to wait for, nor a thread to wait on
    if (repository.getExecutor() != null && repository.getExecutor().isShutdown()) {
      return CompletableFuture.completedFuture(this);
    }

    CompletableFuture<ClientContext> future = new CompletableFuture<>();
    // the limit counts from the call (used_directly.limit)
    final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(contextChangeLimitMs());

    repository.execute(() -> {
      try {
        change.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      } catch (TimeoutException e) {
        log.debug("[featurehub-sdk] the context's features have not arrived in time, they are used when they do");
      } catch (InterruptedException e) {
        // the config was closed, which ends the wait
        Thread.currentThread().interrupt();
      } catch (ExecutionException e) {
        log.error("Failed to update", e);
        future.completeExceptionally(e);
        return;
      }

      future.complete(this);
    });


    return future;
  }
}
