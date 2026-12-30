package io.featurehub.client.edge;

import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureStateUtils;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.Readiness;
import io.featurehub.sse.model.SSEResultState;
import io.featurehub.client.utils.SafeLog;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

/**
 * The connection bookkeeping shared by the streaming (SSE) clients: which connection is current, the context it is
 * for, whether callers must wait for features, and when the retryer (rather than us) is going to reconnect.
 *
 * A connection is claimed before it is made, and everything a connection reports (events, closes, failures) is only
 * acted on while it is still the current one. A connection that has been replaced (e.g. by a context change) or closed
 * may still deliver callbacks, and these are ignored.
 *
 * Nothing that calls into listeners or futures is ever done while holding the lock. The retryer is told to reconnect, or
 * to cancel its reconnects, while holding it, as both only queue or cancel work and never call back into us. Doing
 * them in the same step as the retry is marked pending (or cleared) means a cancel can never run between a lost
 * connection being released and its reconnect being queued, which would leave that reconnect to run anyway. For the
 * same reason, everything a connection tells the retryer (e.g. a failure event that stops it) is checked and told in
 * one locked step, so a replaced connection never reaches the retryer. Applying an event to the repository can't be
 * done under the lock, so an event a replaced connection was already applying can still be written.
 *
 * @param <S> - the client library's connection, e.g. an OKHttp EventSource
 */
public class StreamingConnectionTracker<S> {
  private static final Logger log = LoggerFactory.getLogger(StreamingConnectionTracker.class);
  private final Object lock = new Object();
  private final InternalFeatureRepository repository;
  private final FeatureHubConfig config;
  private final EdgeRetryService retryer;
  // the short-connection threshold (featurehub-protocol.yaml streaming.last_event_id.short_connections). Only tests
  // lower it.
  private final LongSupplier shortConnectionMs;
  @Nullable private Connection<S> current;
  @Nullable private String header;
  // the repository's count of context changes for header (transport.context_of_features). Guarded by lock
  private long repositoryContext;
  @NotNull private String contextSha = "0";
  // short connections in a row, and whether we have warned about them since the last connection that wasn't short
  private int consecutiveShort;
  private boolean warnedShort;
  // FeatureHub told us the environment is stale (edge.stale): we stop, and it is not a failure
  private volatile boolean environmentStale;
  @Nullable private String lastEventId;
  // an event's features couldn't be read (featurehub-protocol.yaml last_event_id.unreadable_events): no event id is
  // kept until a full set has been applied, so the next connection gets every feature again
  private boolean eventLost;
  // have we had features (or been told we can't have them) for the current context? Until we have, server evaluated
  // callers must wait. A reconnect doesn't change this, the features we have are still for this context.
  private boolean contextHasFeatures;
  // have the current context's features actually arrived? Only then do we resume with a Last-Event-ID, see
  // claimLocked
  private boolean receivedFeatures;
  // a connection was lost and the retryer will reconnect once it has backed off, so we must not connect before then
  private boolean retryPending;
  // added to by callers' threads and drained by connection threads
  private final List<CompletableFuture<Readiness>> waitingClients = new ArrayList<>();
  // held while an event is applied, and by close(), which so waits for it (transport.replaced_connection). Only ever
  // taken before lock
  private final Object applying = new Object();
  // once closed we never connect again. Set under the lock.
  private volatile boolean closed;

  /**
   * One connection (or attempt at one), with the context it was claimed for.
   */
  public static final class Connection<S> {
    @Nullable private final String header;
    @NotNull private final String contextSha;
    @Nullable private final String lastEventId;
    // the change of context it is for, as the repository counts them
    private final long context;
    @Nullable private volatile S source;
    // claimed just before its request is made, so this is when the short-connection threshold starts
    private final long requestedAt = System.nanoTime();
    private volatile boolean opened;
    // has it sent an event showing it works (ack, features, feature, delete_feature, config or bye), so the count of
    // failures resets once it is past the short-connection threshold?
    private volatile boolean resetDue;
    private volatile boolean saidBye;
    // have we told the retryer it worked, so it resets its backoff?
    private volatile boolean reportedWorking;

    Connection(@Nullable String header, @NotNull String contextSha, @Nullable String lastEventId) {
      this(header, contextSha, lastEventId, 0);
    }

    Connection(@Nullable String header, @NotNull String contextSha, @Nullable String lastEventId, long context) {
      this.context = context;
      this.header = header;
      this.contextSha = contextSha;
      this.lastEventId = lastEventId;
    }

    /**
     * @return the x-featurehub header (context) to connect with, if any
     */
    public @Nullable String getHeader() {
      return header;
    }

    /**
     * @return the contextSha query parameter to connect with
     */
    public @NotNull String getContextSha() {
      return contextSha;
    }

    /**
     * @return the Last-Event-ID to resume from, if any
     */
    public @Nullable String getLastEventId() {
      return lastEventId;
    }

    /**
     * The stream has opened.
     */
    public void opened() {
      opened = true;
    }

    /**
     * @return true if less than the threshold has passed since the request was sent
     */
    public boolean isShort(long thresholdMs) {
      return (System.nanoTime() - requestedAt) / 1_000_000L < thresholdMs;
    }

    /**
     * @return true if it has lasted the short-connection threshold and sent an event showing it works
     */
    public boolean worked(long thresholdMs) {
      return resetDue && !isShort(thresholdMs);
    }
  }

  /**
   * What a context change needs the client to do once the lock has been released.
   */
  public static final class ContextChange<S> {
    @Nullable private final S previous;
    @Nullable private final Connection<S> connection;

    ContextChange(@Nullable S previous, @Nullable Connection<S> connection) {
      this.previous = previous;
      this.connection = connection;
    }

    /**
     * @return the old context's connection, which the client must close
     */
    public @Nullable S getPrevious() {
      return previous;
    }

    /**
     * @return a connection claimed for the new context, which the client must make
     */
    public @Nullable Connection<S> getConnection() {
      return connection;
    }
  }

  /**
   * A connection that ends less than this long after its request was sent is a failure, whatever it delivered: a cache
   * in front of Edge replaying a closed stream (featurehub-protocol.yaml streaming.last_event_id.short_connections).
   */
  public static final long SHORT_CONNECTION_MS = 10_000L;
  /**
   * After this many short connections in a row, we warn once.
   */
  static final int SHORT_CONNECTIONS_WARNING = 3;

  public StreamingConnectionTracker(@NotNull InternalFeatureRepository repository, @NotNull FeatureHubConfig config,
                                    @NotNull EdgeRetryService retryer) {
    this(repository, config, retryer, () -> SHORT_CONNECTION_MS);
  }

  /**
   * @param shortConnectionMs - the short-connection threshold, for tests only (the specification does not let
   *                          applications change it). Asked each time it is needed.
   */
  public StreamingConnectionTracker(@NotNull InternalFeatureRepository repository, @NotNull FeatureHubConfig config,
                                    @NotNull EdgeRetryService retryer, @NotNull LongSupplier shortConnectionMs) {
    this.repository = repository;
    this.config = config;
    this.retryer = retryer;
    this.shortConnectionMs = shortConnectionMs;
  }

  /**
   * @deprecated a stream works once it has sent a FeatureHub event and lasted {@link #SHORT_CONNECTION_MS}
   */
  @Deprecated
  public static long workingStreamMs(@NotNull EdgeRetryService retryer) {
    return SHORT_CONNECTION_MS;
  }

  /**
   * Claims a new connection unless one is already current (connecting or connected), or the retryer is backing off
   * before reconnecting.
   *
   * @param retrying - true if this is the retryer reconnecting once it has backed off
   * @return the connection the client must now make, or null if it must not
   */
  public @Nullable Connection<S> claim(boolean retrying) {
    synchronized (lock) {
      return claimLocked(retrying);
    }
  }

  private @Nullable Connection<S> claimLocked(boolean retrying) {
    if (closed || retryer.isStopped() || current != null || (retryPending && !retrying)) {
      return null;
    }

    if (retrying && retryer.isReconnectCancelled()) {
      // a context change cancelled this reconnect after it had started. Checked under the lock (as the cancel is made),
      // so it can't claim a connection meant for a later reconnect, once that has backed off.
      return null;
    }

    // only resume if this context's features have arrived. If they haven't, a server that thinks we are up to date
    // sends nothing at all, and callers would wait for features that never come. Being told we can't have them (a
    // failure) doesn't count.
    current = new Connection<>(header, contextSha, receivedFeatures ? lastEventId : null, repositoryContext);
    retryPending = false;

    return current;
  }

  /**
   * The client has made the connection.
   *
   * @return false if it has been replaced or we were closed in the meantime, and the client must close it
   */
  public boolean attach(@NotNull Connection<S> connection, @NotNull S source) {
    synchronized (lock) {
      if (current != connection) {
        return false;
      }

      connection.source = source;
      return true;
    }
  }

  public boolean isCurrent(@NotNull Connection<S> connection) {
    synchronized (lock) {
      return current == connection;
    }
  }

  public boolean isClosed() {
    return closed;
  }

  /**
   * Applies an event the connection has received. Ignored if the connection has been replaced, as anything it sends
   * is for the old context.
   *
   * @param reconnector - told to the retryer
   * @return false if the client must drop the connection (closing it and reporting it lost), because applying the
   * event failed in a way that leaves the connection unusable
   */
  public boolean process(@NotNull Connection<S> connection, @NotNull EdgeReconnector reconnector, @Nullable String type,
                         @Nullable String id, @Nullable String data) {
    if (!isCurrent(connection)) {
      log.trace("[featurehub-sdk] ignoring an event from a superseded connection");
      return true;
    }

    final SSEResultState state = retryer.fromValue(type);

    if (state == null) { // ignore unknown states
      return true;
    }

    final boolean carriesFeatures = state == SSEResultState.FEATURES || state == SSEResultState.FEATURE ||
      state == SSEResultState.DELETE_FEATURE;

    // some libraries (e.g. Jersey) give an event with no data as empty rather than null
    if ((data == null || data.isEmpty()) && (carriesFeatures || state == SSEResultState.CONFIG)) {
      // there is nothing to apply, so it mustn't count as the context's features arriving, nor be resumed from
      log.debug("[featurehub-sdk] ignoring {} event with no data", state);

      if (carriesFeatures) {
        lostEvent(connection);
      }

      return true;
    }

    try {
      // an event's data is never logged: a damaged one can have a URL in any field (featurehub_edge.request_url.in_logs)
      log.trace("[featurehub-sdk] decode {} event", state);

      if (state == SSEResultState.ACK) {
        // ignored whatever its data: Edge's heartbeat is an ack whose data is a JSON string, not an object
        log.trace("[featurehub-sdk] ack");
      } else if (state == SSEResultState.FAILURE) {
        // stops the retryer for good, so only if we are still current. Otherwise a context change racing this event
        // would have the old context's failure stop the new context's connection.
        // The repository's context is checked first: it changes before we are told, and a rejection of the old one
        // must not stop the new one's connection (providers.context_change.requests.superseded).
        final boolean[] told = {false};

        repository.applyForContext(connection.context, () -> {
          if (tellRetryer(connection, EdgeConnectionState.API_KEY_NOT_FOUND, reconnector)) {
            told[0] = true;
            // a failure need not carry any data, it still has to be recorded
            retryer.convertSSEState(state, data, repository, config.getEnvironmentId());
          }
        });

        if (!told[0]) {
          return true;
        }
      } else if (state == SSEResultState.CONFIG) {
        if (isEdgeStale(data)) {
          // stops the retryer, so like a failure only if we are still current, and for the repository's context
          final boolean[] stale = {false};

          repository.applyForContext(connection.context, () -> {
            synchronized (lock) {
              if (current != connection) {
                return;
              }

              environmentStale = true;
              retryer.edgeConfigInfo(data);
            }

            stale[0] = true;
            // nothing more is requested and it is not a failure
            repository.markEnvironmentStale();
          });

          // the client drops the connection
          return !stale[0];
        }
      } else {
        // still current is checked again as it is applied, in one step: a config that closes this connection to
        // replace it waits, or the event is not applied (transport.replaced_connection.nothing_from_the_old_one). Not
        // under lock, so a context change is never held up by an event being applied
        final boolean[] applied = {false};

        if (!repository.applyForContext(connection.context, () -> {
          synchronized (applying) {
            if (isCurrent(connection)) {
              applied[0] = true;
              retryer.convertSSEState(state, data, repository, config.getEnvironmentId());
            }
          }
        })) {
          // the context changed after we checked the connection was current: this is the old context's
          // (transport.context_of_features)
          log.trace("[featurehub-sdk] ignoring {} event for a context that has since changed", state);
          return true;
        }

        if (!applied[0]) {
          log.trace("[featurehub-sdk] ignoring an event from a connection closed as it arrived");
          return true;
        }
      }

      if (state == SSEResultState.BYE) {
        connection.saidBye = true;
      }

      if (state != SSEResultState.FAILURE) {
        // the connection works, so the count of failures resets, but only once it is past the short-connection
        // threshold (otherwise when it is lost)
        connection.resetDue = true;

        if (!connection.isShort(shortConnectionMs.getAsLong())) {
          reportWorking(connection, reconnector);
        }
      }

      if (state == SSEResultState.FEATURES || state == SSEResultState.FAILURE) {
        // tell any waiting clients we are now ready. Only the context's features (or being told we can't have them)
        // do, anything else (e.g. a bye before the features) would have them evaluate another context's values. If
        // the connection goes before the features arrive, losing it releases them.
        notifyWaitingClients(connection, state == SSEResultState.FEATURES);
      }
    } catch (Exception e) {
      // those waiting keep waiting, as we still don't have the context's features (releasing them now would have them
      // evaluate another context's values). They are released when the features arrive or the connection goes.
      // the decoder's error can quote the data, so only its kind is logged
      log.error("[featurehub-sdk] failed to decode a {} event: {}", state, SafeLog.error(e));

      if (carriesFeatures) {
        lostEvent(connection);
      }

      return true;
    } catch (LinkageError e) {
      log.error("[featurehub-sdk] You appear to have the wrong version of a library FeatureHub uses (e.g. Jackson) in " +
        "your classpath or a conflicting version and FeatureHub cannot apply features", e);
      // retrying won't fix this
      abandon(connection);
      return false;
    } catch (Error e) {
      // the client must drop the connection (and report it lost), otherwise it stays current for good, so we never
      // reconnect and those waiting are never released
      log.error("[featurehub-sdk] failed to apply a {} event: {}", state, SafeLog.error(e));
      return false;
    }

    // only record the id once the event has been applied, so if we failed to apply it a reconnect has the server send
    // it again
    synchronized (lock) {
      if (current == connection) {
        if (state == SSEResultState.FEATURES) {
          eventLost = false;
        }

        if (id != null && !eventLost) {
          lastEventId = id;
        }
      }
    }

    return true;
  }

  /**
   * An event whose features couldn't be read has not been received: sending its id, or a later one's, would tell Edge
   * the SDK has that change. No id is kept until a full set has been applied, so the next connection gets every
   * feature. It doesn't reconnect early for this.
   */
  private void lostEvent(@NotNull Connection<S> connection) {
    synchronized (lock) {
      if (current == connection) {
        eventLost = true;
        lastEventId = null;
      }
    }
  }

  /**
   * A config event says the environment is stale if it is a JSON object with an edge.stale key, whatever its value.
   * Anything else (no such key, or data that is not a JSON object) is ignored.
   */
  private boolean isEdgeStale(@Nullable String data) {
    if (data == null) {
      return false;
    }

    try {
      return repository.getJsonObjectMapper().readMapValue(data).containsKey("edge.stale");
    } catch (Exception e) {
      log.trace("[featurehub-sdk] ignoring a config event that is not a JSON object");
      return false;
    }
  }

  /**
   * The connection has shown it works and is past the short-connection threshold: the retryer resets its backoff, once.
   */
  private void reportWorking(@NotNull Connection<S> connection, @NotNull EdgeReconnector reconnector) {
    synchronized (lock) {
      if (current != connection || connection.reportedWorking) {
        return;
      }

      connection.reportedWorking = true;
      retryer.edgeResult(EdgeConnectionState.SUCCESS, reconnector);
    }
  }

  /**
   * Tells the retryer how the connection is doing, as long as it is still the current one. Done under the lock, so a
   * connection a context change has replaced can never reach the retryer.
   *
   * @return false if the connection had been replaced or closed, so the retryer wasn't told
   */
  private boolean tellRetryer(@NotNull Connection<S> connection, @NotNull EdgeConnectionState state,
                              @NotNull EdgeReconnector reconnector) {
    synchronized (lock) {
      if (current != connection) {
        return false;
      }

      retryer.edgeResult(state, reconnector);
      return true;
    }
  }

  /**
   * The connection has gone, or could not be made. If it is still the current one, tell the retryer, which will
   * reconnect once it has backed off (if the failure may go away), and don't leave anyone waiting on it.
   *
   * @param status - the HTTP status Edge answered with, or 0 if there wasn't one
   * @return false if the connection had already been replaced or closed, so nothing was done
   */
  public boolean connectionLost(@NotNull Connection<S> connection, int status, @NotNull EdgeReconnector reconnector) {
    if (EdgeStatus.requestsArePointless(status) && !repository.applyForContext(connection.context, () -> { })) {
      // a rejection of a context the repository has already moved on from: we are about to be told of the change,
      // which replaces this connection. It must not stop the new context's (providers.context_change.requests)
      log.trace("[featurehub-sdk] ignoring a rejection ({}) of a context that has since changed", status);
      return false;
    }

    final List<CompletableFuture<Readiness>> waiting;
    final boolean isShort = connection.isShort(shortConnectionMs.getAsLong());
    boolean warnShort = false;
    boolean reconnecting = false;

    synchronized (lock) {
      waiting = releaseLocked(connection, true);

      if (waiting == null) {
        return false;
      }

      // a connection that failed before its stream opened is a failure as usual, not a short connection
      if (connection.opened) {
        if (isShort) {
          consecutiveShort++;
          warnShort = consecutiveShort >= SHORT_CONNECTIONS_WARNING && !warnedShort;
          warnedShort = warnedShort || warnShort;
        } else {
          consecutiveShort = 0;
          warnedShort = false;
        }
      }

      try {
        tellRetryerLost(connection, status, isShort, reconnector);
      } catch (RuntimeException e) {
        // e.g. the retryer's pool was shut down under it. No reconnect is coming, so a later poll or context change
        // may connect, and those waiting must still be released below.
        log.error("[featurehub-sdk] failed to tell the retryer the connection was lost: {}", SafeLog.error(e));
        retryPending = false;
      }

      // a reconnect is coming, so those waiting for a server evaluated context's features wait for it: a context
      // change doesn't finish before its features arrive, the source stops for good, we are closed or its limit
      // passes (providers.context_change.single_context.used_directly)
      if (retryPending && !retryer.isStopped() && !EdgeStatus.requestsArePointless(status) && !waiting.isEmpty()) {
        waitingClients.addAll(waiting);
        reconnecting = true;
      }
    }

    if (warnShort) {
      log.warn("[featurehub-sdk] {} event streams in a row from {} ended within {}ms of being requested: something in " +
          "front of FeatureHub Edge (a cache or CDN) is ending them early. Edge's event streams must not be cached, " +
          "they must be passed through.", SHORT_CONNECTIONS_WARNING, SafeLog.url(config.baseUrl()), shortConnectionMs.getAsLong());
    }

    if (!reconnecting) {
      // if the retryer has stopped there won't be a reconnect
      stopped(waiting, retryer.isStopped());
    }

    return true;
  }

  // must hold the lock
  private void tellRetryerLost(@NotNull Connection<S> connection, int status, boolean isShort,
                               @NotNull EdgeReconnector reconnector) {
    if (EdgeStatus.requestsArePointless(status)) {
      // every 4xx, 429 included: the key is rejected, and retrying won't change that
      retryer.edgeResult(EdgeConnectionState.API_KEY_NOT_FOUND, reconnector);
      return;
    }

    if (EdgeStatus.isRetriedStatus(status)) {
      // Edge is failing (a 5xx), or it isn't a valid answer (a 1xx or 3xx): backed off for longer than a network error
      retryer.edgeResult(EdgeConnectionState.SERVER_ERROR, reconnector);
      return;
    }

    if (isShort) {
      // a short connection is a failure, and nothing it delivered resets the count of failures
      retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector);
      return;
    }

    if (connection.resetDue && !connection.reportedWorking) {
      // an event earned a reset during the threshold, made now it has passed, before the end is counted
      connection.reportedWorking = true;
      retryer.edgeResult(EdgeConnectionState.SUCCESS, reconnector);
    }

    // a bye ends a connection cleanly. Without one (a network error, a timeout, or the stream just ending) it ended with an error, and is a failure: backed off
    retryer.edgeResult(connection.saidBye ? EdgeConnectionState.SERVER_SAID_BYE : EdgeConnectionState.CONNECTION_FAILURE,
      reconnector);
  }

  /**
   * The connection could not be made because of a problem retrying won't fix (e.g. the wrong version of a library we
   * use, or a malformed url), so we never connect again.
   */
  public void abandon(@NotNull Connection<S> connection) {
    final List<CompletableFuture<Readiness>> waiting;

    synchronized (lock) {
      waiting = releaseLocked(connection, false);

      if (waiting != null) {
        // every later connection would fail the same way, so never connect again
        closed = true;
      }
    }

    if (waiting != null) {
      // nothing will ever reconnect, so don't leave the retryer's thread running
      retryer.close();
      stopped(waiting, true);
    }
  }

  /**
   * The connection can't be made for its context (e.g. the client library won't send the context's header). Retrying
   * won't fix that, so the retryer isn't told, but unlike {@link #abandon} a later context change (or poll) may still
   * connect. Those waiting are released, and if we never had features we have failed.
   */
  public void rejected(@NotNull Connection<S> connection) {
    final List<CompletableFuture<Readiness>> waiting;

    synchronized (lock) {
      waiting = releaseLocked(connection, false);
    }

    if (waiting != null) {
      EdgeStatus.failIfNeverReady(repository, "streaming");
      complete(waiting);
    }
  }

  /**
   * Releases those who were waiting on a connection that has gone. Anyone who started waiting after it went waits for
   * the reconnect, unless no features are coming at all, in which case nobody must be left waiting, and the
   * connection has failed (stopping_for_good).
   *
   * @param forGood - true if no features are coming
   */
  private void stopped(@NotNull List<CompletableFuture<Readiness>> waiting, boolean forGood) {
    // nothing will reconnect: a permanent failure (Failed before features, Stale after), unless FeatureHub told us the
    // environment is stale. Before anyone is told, so they are told where we are.
    if (forGood && !environmentStale) {
      repository.notify(SSEResultState.FAILURE, "streaming");
    }

    complete(waiting);

    if (forGood) {
      notifyAllWaitingClients();
    }
  }

  /**
   * Releases the connection if it is still the current one. Those waiting on it are taken in the same step, so anyone
   * who starts waiting after this waits for the replacement connection.
   *
   * @param retry - true if the caller is telling the retryer, so until it reconnects nothing else may
   * @return those waiting on the connection if it was the current one, otherwise null
   */
  private @Nullable List<CompletableFuture<Readiness>> releaseLocked(@NotNull Connection<S> connection, boolean retry) {
    if (current != connection) {
      return null;
    }

    current = null;
    retryPending = retry;

    return takeWaitingClients();
  }

  /**
   * A context has been built. For client evaluated keys nothing about the connection changes and nobody waits, we just
   * make sure we are connecting. For server evaluated keys a changed context replaces the connection, and callers wait
   * until we have the context's features.
   *
   * @param change - completed once the caller may carry on
   */
  public @NotNull ContextChange<S> contextChange(@Nullable String newHeader,
                                                 @NotNull CompletableFuture<Readiness> change) {
    return contextChange(newHeader, FeatureStateUtils.contextSha(newHeader), change);
  }

  /**
   * As {@link #contextChange(String, CompletableFuture)}, with the contextSha to connect with.
   */
  public @NotNull ContextChange<S> contextChange(@Nullable String newHeader, @Nullable String newContextSha,
                                                 @NotNull CompletableFuture<Readiness> change) {
    final String sha = newContextSha == null ? FeatureStateUtils.contextSha(newHeader) : newContextSha;
    final boolean serverEvaluated = config.isServerEvaluation();
    S previous = null;
    boolean contextChanged = false;
    final Connection<S> connection;
    final boolean waiting;
    long context = -1;

    if (serverEvaluated) {
      // before the old connection is replaced, so nothing it brings from now on is applied (transport.context_of_features).
      // Not holding our lock: applying an event takes the repository's, then ours.
      context = repository.currentContext(newHeader);
    }

    // done in one step, so a reconnect can't claim the connection between us dropping the old context's connection
    // and deciding whether to wait for the new one (and so tell the caller we are ready before any of its features
    // have arrived)
    synchronized (lock) {
      if (context >= 0) {
        repositoryContext = context;
      }

      if (serverEvaluated && !closed && !retryer.isStopped() && !Objects.equals(newHeader, header)) {
        contextChanged = true;
        header = newHeader;
        contextSha = sha;
        // the context has changed, so the server's event stream is no longer the one we were following
        lastEventId = null;
        eventLost = false;
        contextHasFeatures = false;
        receivedFeatures = false;

        if (current != null) {
          previous = current.source;
          current = null;
        }

        if (retryPending) {
          // the new context needs its features now, rather than once the retryer has backed off. The retryer's
          // reconnect is for the old context, so it must not cut the backoff of a later failure short.
          retryPending = false;
          retryer.cancelReconnects();
        }
      }

      // while the retryer is backing off we leave the reconnect to it, connecting now would ignore the backoff
      connection = claimLocked(false);
      // until we have features for this context, a connection (current or just claimed) will tell us when we have.
      // Once we have them, a reconnect doesn't make them any less valid. While backing off no features are coming.
      waiting = serverEvaluated && !contextHasFeatures && current != null;

      if (waiting) {
        waitingClients.add(change);
      }
    }

    if (contextChanged) {
      log.warn("[featurehub-sdk] please only use server evaluated keys with SSE with one repository per SSE client.");
    }

    if (!waiting) {
      change.complete(repository.getReadiness());
    }

    return new ContextChange<>(previous, connection);
  }

  /**
   * We will never connect again.
   *
   * @return the current connection, which the client must close
   */
  public @Nullable S close() {
    // waits for an event being applied, so nothing the closed connection brought is applied once we are closed
    synchronized (applying) {
      synchronized (lock) {
        closed = true;
        final S source = current == null ? null : current.source;
        current = null;
        return source;
      }
    }
  }

  /**
   * Tells the waiting clients we are ready, as long as the connection is still current. If a context change has
   * replaced it, those waiting are waiting for the new context's features, not the ones the old connection just sent.
   *
   * @param features - true if we now have the context's features, so later callers needn't wait for them
   */
  private void notifyWaitingClients(@NotNull Connection<S> connection, boolean features) {
    final List<CompletableFuture<Readiness>> waiting;

    synchronized (lock) {
      if (current != connection) {
        return;
      }

      // a failure means they don't wait either, but it isn't features we can resume from
      contextHasFeatures = true;

      if (features) {
        receivedFeatures = true;
      }

      waiting = takeWaitingClients();
    }

    complete(waiting);
  }

  /**
   * Tells all waiting clients where we are, used when no features are coming.
   */
  public void notifyAllWaitingClients() {
    final List<CompletableFuture<Readiness>> waiting;

    synchronized (lock) {
      waiting = takeWaitingClients();
    }

    complete(waiting);
  }

  /**
   * A caller has waited as long as it may for its context's features: it is no longer told when they arrive (they are
   * still used).
   */
  public void stopWaiting(@NotNull CompletableFuture<Readiness> change) {
    synchronized (lock) {
      waitingClients.remove(change);
    }
  }

  private List<CompletableFuture<Readiness>> takeWaitingClients() {
    final List<CompletableFuture<Readiness>> waiting = new ArrayList<>(waitingClients);
    waitingClients.clear();
    return waiting;
  }

  // done outside the lock, as completing a future runs its callbacks
  private void complete(List<CompletableFuture<Readiness>> waiting) {
    for (CompletableFuture<Readiness> future : waiting) {
      future.complete(repository.getReadiness());
    }
  }
}
