package io.featurehub.client;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Polls only when features are evaluated, and only if the last poll (successful or not) is older than the interval
 * (featurehub-protocol.yaml polling_transport.passive_polling). An interval of 0 polls once and never again.
 */
public class PassivePollingDelegateEdgeService extends BasePollingDelegateEdgeService {
  private static final Logger log =
      LoggerFactory.getLogger(PassivePollingDelegateEdgeService.class);
  // when the last poll finished, by System.nanoTime(). Null until the first one has.
  private volatile Long whenLastPolled;

  public PassivePollingDelegateEdgeService(
      @NotNull EdgeService edgeService, @NotNull InternalFeatureRepository repo) {
    super(edgeService, repo);
  }

  // this ensures we have something to investigate
  @Override
  public void postPollActivity() {
    // do this first to ensure no-one tries to poll again
    whenLastPolled = System.nanoTime();
    // now clean up all the clients
    super.postPollActivity();
  }

  /**
   * With no features yet, none can be evaluated, which is what makes a passive client poll, so building a context has
   * to. As for any other poll, not until the interval is up.
   */
  @Override
  protected Future<Readiness> retry() {
    return poll();
  }

  @Override
  public Future<Readiness> poll() {
    // most reads end here, without taking the lock. A poll in flight can finish just after this, so super.poll() asks
    // pollDue() again as it claims the request
    return pollDue() ? super.poll() : CompletableFuture.completedFuture(repo.getReadiness());
  }

  @Override
  protected boolean pollDue() {
    final Long last = whenLastPolled;

    if (last == null) {
      return true;
    }

    final long interval = edgeService.currentIntervalMs();

    // an interval of 0 is "poll once": a poll that has just finished must not count as stale
    return interval > 0 && (System.nanoTime() - last) / 1_000_000L >= interval;
  }
}
