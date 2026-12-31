package io.featurehub.client;

import io.featurehub.client.utils.SafeLog;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

abstract public class BasePollingDelegateEdgeService implements EdgeService {
  private static final Logger log = LoggerFactory.getLogger(BasePollingDelegateEdgeService.class);
  // One request is made at a time (featurehub-protocol.yaml polling_transport.serialisation). This is whoever is making
  // it, null if nobody is, and the context being fetched, if one is. If the context changes meanwhile, the change
  // waits in pendingChange for the request to finish. All guarded by edgeService, as is waitingClients.
  @Nullable private Object requester;
  @Nullable private String fetchingContext;
  @Nullable private ContextChange pendingChange;
  protected List<CompletableFuture<Readiness>> waitingClients = new ArrayList<>();
  @NotNull
  protected final EdgeService edgeService;
  @NotNull protected final InternalFeatureRepository repo;

  private static final class ContextChange {
    @Nullable final String header;
    final String contextSha;

    ContextChange(@Nullable String header, String contextSha) {
      this.header = header;
      this.contextSha = contextSha;
    }
  }

  public BasePollingDelegateEdgeService(@NotNull EdgeService edgeService, @NotNull InternalFeatureRepository repo) {
    this.edgeService = edgeService;
    this.repo = repo;
  }

  @Override
  public @NotNull Future<Readiness> contextChange(@Nullable String newHeader, String contextSha) {
    if (edgeService.isStopped()) {
      return CompletableFuture.completedFuture(repo.getReadiness());
    }

    final ContextChange change = new ContextChange(newHeader, contextSha);
    final Object me = new Object();
    final boolean needed;

    synchronized (edgeService) {
      needed = edgeService.needsContextChange(newHeader, contextSha);

      if (needed && requester != null) {
        // busyness does not matter to a new context, we HAVE to ask for it, but not until the request in flight has
        // finished. There is only ever one context, so this replaces any other that is waiting.
        if (pendingChange != null || !contextSha.equals(fetchingContext)) {
          pendingChange = change;
          edgeService.contextChanging(newHeader, contextSha);
        }

        return waitForRequest();
      }

      if (needed) {
        requester = me;
        fetchingContext = contextSha;
      } else {
        pendingChange = null; // back to the context we already have

        // its features haven't arrived but a request is on its way: wait for that one
        if (requester != null && repo.getReadiness() != Readiness.Ready) {
          return waitForRequest();
        }
      }
    }

    if (!needed) {
      if (repo.getReadiness() == Readiness.Ready) {
        return CompletableFuture.completedFuture(Readiness.Ready);
      }

      // featurehub-protocol.yaml polling_transport.context_changed.same_context: the context's request failed, and the
      // application has asked for it again, so it is asked for again, whatever the mode and with an interval of 0 too.
      // A client evaluated context is never sent, so for it this only makes sure polling has started.
      if (!edgeService.isClientEvaluation()) {
        synchronized (edgeService) {
          if (requester == null) {
            requester = me;
            fetchingContext = contextSha;
          } else {
            return waitForRequest();
          }
        }

        return submit(me, () -> request(change));
      }

      return retry();
    }

    log.trace("[featurehubsdk] poll requires a context header change");

    return submit(me, () -> request(change));
  }

  @Override
  public @NotNull Future<Readiness> initialise() {
    // featurehub-protocol.yaml polling_transport.context_changed.initialised_again: with a client evaluated key no
    // context is sent, so building one never asks again. With an interval of 0 an application whose requests have all
    // failed would then have no way to ask, so initialising again asks once more, until one has succeeded.
    if (edgeService.isClientEvaluation() && !edgeService.isStopped() && !repo.sourceAnsweredContext()) {
      final ContextChange change = new ContextChange(null, "0");
      final Object me = new Object();
      boolean ask = false;

      synchronized (edgeService) {
        // not asked yet: contextChange asks, as it does the first time
        if (!edgeService.needsContextChange(change.header, change.contextSha)) {
          if (requester != null) {
            return waitForRequest();
          }

          requester = me;
          fetchingContext = change.contextSha;
          ask = true;
        }
      }

      if (ask) {
        return submit(me, () -> request(change));
      }
    }

    return contextChange(null, "0");
  }

  private Future<Readiness> request(@NotNull ContextChange change) {
    // this replaces any poll that is scheduled, and schedules the next one when it finishes
    prePollActivity();
    return edgeService.contextChange(change.header, change.contextSha);
  }

  private Future<Readiness> submit(@NotNull Object me, @NotNull Callable<Future<Readiness>> request) {
    try {
      return repo.getExecutor().submit(() -> run(me, request));
    } catch (RejectedExecutionException e) {
      // closed: nothing is going to be requested, so nobody must be left waiting for it
      release(false);
      throw e;
    }
  }

  /**
   * Makes the request, and then one for the context if it has changed meanwhile. That is done here, rather than as
   * another task, because those waiting for it may be holding every other thread of the pool.
   */
  private Readiness run(@NotNull Object me, @NotNull Callable<Future<Readiness>> first) {
    Callable<Future<Readiness>> request = first;

    synchronized (edgeService) {
      // the context changed while this waited for a thread: only the latest is asked for, as asking for the earlier one
      // would make it current again (featurehub-protocol.yaml transport.context_of_features)
      if (requester == me && pendingChange != null) {
        final ContextChange latest = pendingChange;
        pendingChange = null;
        fetchingContext = latest.contextSha;
        request = () -> request(latest);
      }
    }

    while (true) {
      Readiness readiness;

      try {
        readiness = request.call().get();
      } catch (Exception e) {
        log.error("[featurehub-sdk] failed to poll: {}", SafeLog.error(e));
        readiness = repo.getReadiness();
      }

      postPollActivity();

      synchronized (edgeService) {
        if (requester != me) {
          return readiness;
        }

        final ContextChange next = pendingChange;
        pendingChange = null;
        fetchingContext = next == null ? null : next.contextSha;
        // if the change was withdrawn as we finished there is nothing to request, only those waiting to tell
        request = next == null ? () -> CompletableFuture.completedFuture(repo.getReadiness()) : () -> request(next);
      }
    }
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

  /**
   * Is a poll wanted now? Asked holding edgeService as the request is claimed, so none can start or finish meanwhile.
   */
  protected boolean pollDue() {
    return true;
  }

  protected void prePollActivity() {
    // do nothing (used by active)
  }

  protected void postPollActivity() {
    release(true);
  }

  /**
   * Nothing is in flight: tell everyone waiting, unless a changed context is to be requested next.
   */
  private void release(boolean pendingIsNext) {
    final List<CompletableFuture<Readiness>> clients;

    synchronized (edgeService) {
      if (pendingIsNext && pendingChange != null && !edgeService.isStopped() &&
        edgeService.needsContextChange(pendingChange.header, pendingChange.contextSha)) {
        return; // those waiting wait for it
      }

      requester = null;
      fetchingContext = null;
      pendingChange = null;
      clients = new ArrayList<>(waitingClients);
      waitingClients.clear();
    }

    final Readiness readiness = repo.getReadiness();
    clients.forEach(c -> c.complete(readiness));
  }

  @Override
  public Future<Readiness> poll() {
    if (edgeService.isStopped()) {
      return CompletableFuture.completedFuture(repo.getReadiness());
    }

    final Object me = new Object();

    synchronized (edgeService) {
      if (requester != null) {
        return waitForRequest();
      }

      if (!pollDue()) {
        return CompletableFuture.completedFuture(repo.getReadiness());
      }

      requester = me;
    }

    log.trace("calling poll directly");
    return submit(me, edgeService::poll);
  }

  /*
   *
   * ALL BELOW ARE PURE DELEGATES
   *
   */
  /**
   * The context is about to change: the client is told now, so an answer in flight for the old context is ignored.
   * {@link #contextChange(String, String)} then asks for the new one, once any request in flight has finished.
   */
  @Override
  public void contextChanging(@Nullable String newHeader, @NotNull String contextSha) {
    synchronized (edgeService) {
      edgeService.contextChanging(newHeader, contextSha);
    }
  }

  @Override
  public void contextAttributes(@NotNull Map<String, List<String>> attributes) {
    edgeService.contextAttributes(attributes);
  }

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
