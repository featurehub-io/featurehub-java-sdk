package io.featurehub.client;

import java.util.concurrent.CompletableFuture;
import org.jetbrains.annotations.NotNull;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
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
    return start(false);
  }

  /**
   * init(): as build(), and with polling whose requests have all failed, it asks once more
   * (featurehub-protocol.yaml polling_transport.context_changed.initialised_again).
   */
  Future<ClientContext> initialise() {
    return start(true);
  }

  private Future<ClientContext> start(boolean initialising) {
    // A client evaluated context is evaluated against the features held (featurehub-protocol.yaml
    // providers.context_change.when_local): this only makes sure the connection has started. That is done from the
    // caller's thread, and get() waits for its first request in the thread that calls it. A thread of the
    // repository's pool blocked here could leave that request with no thread to run on.
    final Future<Readiness> started;

    try {
      started = initialising ? edgeService.initialise() : edgeService.contextChange(null, "0");
    } catch (RejectedExecutionException e) {
      // the config has closed: there is no connection to start, nor a thread to start it on
      return CompletableFuture.completedFuture(this);
    }

    return new Started(started);
  }

  /** Done once the connection's first request is: its outcome, a failure included, changes nothing for the context. */
  private final class Started implements Future<ClientContext> {
    private final Future<Readiness> started;

    Started(Future<Readiness> started) {
      this.started = started;
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      return false;
    }

    @Override
    public boolean isCancelled() {
      return false;
    }

    @Override
    public boolean isDone() {
      return started == null || started.isDone();
    }

    @Override
    public ClientContext get() throws InterruptedException {
      try {
        if (started != null) {
          started.get();
        }
      } catch (ExecutionException | java.util.concurrent.CancellationException ignored) {
      }

      return ClientEvalFeatureContext.this;
    }

    @Override
    public ClientContext get(long timeout, @NotNull TimeUnit unit) throws InterruptedException, TimeoutException {
      try {
        if (started != null) {
          started.get(timeout, unit);
        }
      } catch (ExecutionException | java.util.concurrent.CancellationException ignored) {
      }

      return ClientEvalFeatureContext.this;
    }
  }

  /**
   * We never close anything, it is controlled in the FeatureConfig
   */
  @Override
  public void close() {
  }
}
