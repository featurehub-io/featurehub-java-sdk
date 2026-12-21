package io.featurehub.client;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

abstract public class BasePollingDelegateEdgeService implements EdgeService {
  private static final Logger log = LoggerFactory.getLogger(BasePollingDelegateEdgeService.class);
  // how many requests have been asked for and not finished, and the context being fetched, if one is. Guarded by
  // edgeService, as is waitingClients.
  private int inFlight = 0;
  @Nullable private String fetchingContext;
  protected List<CompletableFuture<Readiness>> waitingClients = new ArrayList<>();
  @NotNull
  protected final EdgeService edgeService;
  @NotNull protected final InternalFeatureRepository repo;

  public BasePollingDelegateEdgeService(@NotNull EdgeService edgeService, @NotNull InternalFeatureRepository repo) {
    this.edgeService = edgeService;
    this.repo = repo;
  }

  @Override
  public @NotNull Future<Readiness> contextChange(@Nullable String newHeader, String contextSha) {
    if (edgeService.isStopped()) {
      return CompletableFuture.completedFuture(repo.getReadiness());
    }

    final boolean needed;

    synchronized (edgeService) {
      needed = edgeService.needsContextChange(newHeader, contextSha);

      // it is already being fetched, or its features haven't arrived but a request is on its way: wait for that one
      if (needed ? contextSha.equals(fetchingContext) : (inFlight > 0 && repo.getReadiness() != Readiness.Ready)) {
        return waitForRequest();
      }

      if (needed) {
        inFlight++;
        fetchingContext = contextSha;
      }
    }

    if (!needed) {
      return repo.getReadiness() == Readiness.Ready ? CompletableFuture.completedFuture(Readiness.Ready) : retry();
    }

    // busyness does not matter here, we HAVE to poll with the next context change header
    log.trace("[featurehubsdk] poll requires a context header change");

    return repo.getExecutor()
      .submit(
        () -> {
          try {
            // this replaces any poll that is scheduled, and schedules the next one when it finishes
            prePollActivity();
            return edgeService.contextChange(newHeader, contextSha).get();
          } catch (Exception e) {
            log.error("failed to context change", e);
            return repo.getReadiness();
          } finally {
            log.trace("looping again cc");

            synchronized (edgeService) {
              if (contextSha.equals(fetchingContext)) {
                fetchingContext = null;
              }
            }

            postPollActivity();
          }
        });
  }

  /**
   * The context has been asked for but its features haven't arrived, and nothing is on its way. The next poll asks
   * again.
   */
  protected Future<Readiness> retry() {
    return CompletableFuture.completedFuture(repo.getReadiness());
  }

  // holding edgeService
  private Future<Readiness> waitForRequest() {
    final CompletableFuture<Readiness> change = new CompletableFuture<>();
    waitingClients.add(change);
    return change;
  }

  protected void prePollActivity() {
    // do nothing (used by active)
  }

  protected void postPollActivity() {
    List<CompletableFuture<Readiness>> clients = new ArrayList<>();

    // once nothing is in flight, tell all the clients
    synchronized (edgeService) {
      inFlight--;

      if (inFlight == 0) {
        clients.addAll(waitingClients);
        waitingClients.clear();
      }
    }

    final Readiness readiness = repo.getReadiness();
    clients.forEach(c -> c.complete(readiness));
  }

  @Override
  public Future<Readiness> poll() {
    if (edgeService.isStopped()) {
      return CompletableFuture.completedFuture(repo.getReadiness());
    }

    synchronized (edgeService) {
      if (inFlight > 0) {
        return waitForRequest();
      }

      inFlight++;
    }

    return repo.getExecutor()
      .submit(
        () -> {
          log.trace("calling poll directly");
          try {
            return edgeService.poll().get();
          } catch (Exception e) {
            log.error("failed to poll", e);
            return repo.getReadiness();
          } finally {
            log.trace("finished polling");
            postPollActivity();
          }
        });
  }

  /*
   *
   * ALL BELOW ARE PURE DELEGATES
   *
   */
  @Override
  public boolean isClientEvaluation() {
    return edgeService.isClientEvaluation();
  }

  @Override
  public boolean isStopped() {
    return edgeService.isStopped();
  }

  @Override
  public void close() {
    // always close, even if stopped (e.g. the server rejected our requests), so the client releases its resources
    edgeService.close();
  }

  @Override
  public @NotNull FeatureHubConfig getConfig() {
    return edgeService.getConfig();
  }


  @Override
  public long currentInterval() {
    return edgeService.currentInterval();
  }

  @Override
  public long currentIntervalMs() {
    return edgeService.currentIntervalMs();
  }
}
