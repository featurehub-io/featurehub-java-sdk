package io.featurehub.client;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ServerEvalFeatureContext extends BaseClientContext {
  private static final Logger log = LoggerFactory.getLogger(ServerEvalFeatureContext.class);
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

  @Override
  public void close() {
    super.close();

    newFeatureStateHandler.cancel();
    featureUpdatedHandler.cancel();
  }

  @Override
  public Future<ClientContext> build() {
    String newHeader = FeatureStateUtils.generateXFeatureHubHeaderFromMap(attributes);

    if (newHeader != null || xHeader != null) {
      if ((newHeader != null && xHeader == null) || newHeader == null || !newHeader.equals(xHeader)) {
        xHeader = newHeader;

        // once the connection has stopped for good nothing can be fetched, so the context is only recorded
        // (featurehub-protocol.yaml providers.context_change)
        if (!repository.isConnectionFailed() && !repository.isEnvironmentStale()) {
          repository.contextChanging();
        }
      }
    }

    edgeService.contextAttributes(attributes);
    Future<?> change = edgeService.contextChange(newHeader, FeatureStateUtils.contextSha(newHeader));

    xHeader = newHeader;

    // the config has closed: there is nothing to wait for, nor a thread to wait on
    if (repository.getExecutor() != null && repository.getExecutor().isShutdown()) {
      return CompletableFuture.completedFuture(this);
    }

    CompletableFuture<ClientContext> future = new CompletableFuture<>();

    repository.execute(() -> {
      try {
        change.get();

        future.complete(this);
      } catch (Exception e) {
        log.error("Failed to update", e);
        future.completeExceptionally(e);
      }
    });


    return future;
  }
}
