package io.featurehub.client;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/**
 * This class is ONLY used when we are doing client side evaluation. So the edge service stays the same.
 */
class ClientEvalFeatureContext extends BaseClientContext {

  public ClientEvalFeatureContext(FeatureHubConfig config, InternalFeatureRepository repository,
                                  EdgeService edgeService) {
    super(repository, edgeService);
  }

  // this doesn't matter for client eval
  @Override
  public Future<ClientContext> build() {
    try {
      return CompletableFuture.supplyAsync(() -> {
        try {
          edgeService.contextChange(null, "0").get();
        } catch (InterruptedException|ExecutionException ignored) {
        }

        return this;
      }, repository.getExecutor());
    } catch (RejectedExecutionException e) {
      // the config has closed: there is no connection to start, nor a thread to start it on
      return CompletableFuture.completedFuture(this);
    }
  }

  /**
   * We never close anything, it is controlled in the FeatureConfig
   */
  @Override
  public void close() {
  }
}
