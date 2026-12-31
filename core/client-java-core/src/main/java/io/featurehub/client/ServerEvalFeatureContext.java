package io.featurehub.client;

import io.featurehub.client.utils.SafeLog;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ServerEvalFeatureContext extends BaseClientContext {
  private static final Logger log = LoggerFactory.getLogger(ServerEvalFeatureContext.class);
  /**
   * The longest build() waits for a changed context's features, whatever the transport. Features that arrive later
   * are still used (featurehub-protocol.yaml providers.context_change.single_context.used_directly.limit).
   */
  public static final long CONTEXT_CHANGE_LIMIT_MS = 10_000L;
  // the header and attributes last given to the connection, which a connection that replaces it is given
  private volatile String xHeader;
  private volatile Map<String, List<String>> givenAttributes = new HashMap<>();
  // a server evaluated key is for one user (providers.context_change.single_context.one_user_enforced): has a context
  // said who it is, and its user key (null for an anonymous user). Guarded by this
  private boolean userKnown;
  private String user;
  // the attributes last built, which a refused context goes back to
  private Map<String, List<String>> builtAttributes = new HashMap<>();
  // see contextGiven()
  private volatile boolean contextGiven;
  // what the last context sent waits on, which init() on a running connection gives back (one_user_enforced
  // .already_running)
  private volatile CompletableFuture<ClientContext> lastBuild;
  // the last context asked for, of which connection, and its answer: the same context asked for again waits for it if
  // it is in flight, asks again if it failed, and otherwise asks nothing once the source has answered
  // (featurehub-protocol.yaml polling_transport.context_changed.same_context)
  private volatile Ask lastAsk;

  private static final class Ask {
    final EdgeService edge;
    final String header;
    final Future<?> answer;

    Ask(EdgeService edge, String header, Future<?> answer) {
      this.edge = edge;
      this.header = header;
      this.answer = answer;
    }
  }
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

  /**
   * {@link FeatureHubConfig#init()}: connects, but a context with no attributes does not say who the user is
   * (one_user_enforced.who_the_user_is), so the user key set afterwards is the user's.
   */
  Future<ClientContext> buildBeforeUser() {
    synchronized (this) {
      // already running with this context, the user's or nobody's yet: no request, and the user stays the same
      // (featurehub-protocol.yaml providers.context_change.single_context.one_user_enforced.already_running,
      // known_before_initialisation)
      final CompletableFuture<ClientContext> running = lastBuild;
      if (contextGiven && running != null && !running.isCompletedExceptionally() &&
          (userKnown ? attributes.equals(builtAttributes) : attributes.isEmpty())) {
        return running;
      }

      if (!userKnown && attributes.isEmpty()) {
        return buildContext();
      }
    }

    return build();
  }

  /**
   * Sends the context to FeatureHub, and waits for its features (for up to 10 seconds). A server evaluated key is for
   * one user: a context with another user key, or that signs the user in or out, fails with
   * {@link AnotherUserException}, makes no request, and the context goes back to what it was. Close this configuration
   * and create a new one for another user.
   */
  @Override
  public Future<ClientContext> build() {
    synchronized (this) {
      final String newUser = userOf(attributes);

      if (userKnown && !Objects.equals(newUser, user)) {
        attributes.clear();
        attributes.putAll(builtAttributes);
        log.error("[featurehub-sdk] a server evaluated key is for one user, and this context is another's: refused");

        final CompletableFuture<ClientContext> refused = new CompletableFuture<>();
        refused.completeExceptionally(new AnotherUserException());
        return refused;
      }

      userKnown = true;
      user = newUser;
      builtAttributes = new HashMap<>(attributes);
    }

    return buildContext();
  }

  // no user key, or an empty one, is an anonymous user. Compared exactly, case included
  private static String userOf(Map<String, List<String>> attributes) {
    final List<String> keys = attributes.get(USER_KEY);
    final String key = keys == null || keys.isEmpty() ? null : keys.get(0);
    return key == null || key.isEmpty() ? null : key;
  }

  /**
   * The config has closed the connection and made another, in another mode say, for the same user: the next build
   * sends the context to it (featurehub-protocol.yaml transport.replaced_connection). Nothing the closed one still
   * brings is used.
   */
  void connectionReplaced(@NotNull EdgeService edge) {
    edgeService = edge;

    // the new connection's first request has the user's current context, a change made while there was no
    // connection included, never an empty one (transport.replaced_connection.carry_on)
    if (contextGiven) {
      final String header = xHeader;
      ask(edge, header, FeatureStateUtils.contextSha(header), true);
    }
  }

  /** Gives the connection the context, and remembers the answer. One that throws has failed, and is asked again. */
  private Future<?> ask(@NotNull EdgeService edge, @Nullable String header, @Nullable String contextSha,
                        boolean withAttributes) {
    try {
      if (withAttributes) {
        edge.contextAttributes(givenAttributes);
      }

      final Future<?> answer = edge.contextChange(header, contextSha);
      lastAsk = new Ask(edge, header, answer);
      return answer;
    } catch (RuntimeException e) {
      final CompletableFuture<Object> failed = new CompletableFuture<>();
      failed.completeExceptionally(e);
      lastAsk = new Ask(edge, header, failed);
      throw e;
    }
  }

  // done, without failing
  private static boolean answered(@NotNull Future<?> answer) {
    if (!answer.isDone() || answer.isCancelled()) {
      return false;
    }

    if (answer instanceof CompletableFuture) {
      return !((CompletableFuture<?>) answer).isCompletedExceptionally();
    }

    try {
      answer.get();
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * The context it is asked for is the one last asked for of this connection: its request in flight, or null if it
   * must be asked again (it failed before the source brought its full set, or only a store has brought features). One the source has answered, or that has
   * stopped for good, needs nothing: a completed answer.
   */
  private @Nullable Future<?> sameContext(@NotNull EdgeService edge, @Nullable String header) {
    final Ask ask = lastAsk;

    if (!contextGiven || ask == null || ask.edge != edge || !Objects.equals(ask.header, header) ||
        !Objects.equals(xHeader, header)) {
      return null;
    }

    if (!ask.answer.isDone()) {
      return ask.answer;
    }

    if (answered(ask.answer) && (repository.sourceAnsweredContext() || repository.isConnectionFailed() ||
        repository.isEnvironmentStale())) {
      return ask.answer;
    }

    // a connection that brought the full set and then failed has answered: its error was the first build's to give
    // (featurehub-protocol.yaml polling_transport.context_changed.same_context)
    if (repository.sourceAnsweredContext()) {
      return CompletableFuture.completedFuture(null);
    }

    return null;
  }

  /**
   * @return true once a context has been given to the connection (init() included): until then a read must not make
   * a passive refresh, which would ask without it (featurehub-protocol.yaml providers.initialisation.first_request)
   */
  boolean contextGiven() {
    return contextGiven;
  }

  /**
   * Sends the change to the connection the build started with. If the config has replaced it meanwhile, the new one
   * may have been given the context as it was before this change: it is sent there too, and that is what is waited for
   * (featurehub-protocol.yaml transport.replaced_connection.carry_on). xHeader has the new context by now, so a
   * replacement made from here on is given it.
   */
  private Future<?> changeOn(@NotNull EdgeService started, @Nullable String newHeader, @Nullable String contextSha) {
    // buildContext gave it the attributes already
    final Future<?> change = ask(started, newHeader, contextSha, false);
    final EdgeService current = this.edgeService;

    if (current == started) {
      return change;
    }

    return ask(current, newHeader, contextSha, true);
  }

  private Future<ClientContext> buildContext() {
    // one connection for the whole build, though the config may replace it meanwhile
    final EdgeService edgeService = this.edgeService;
    String newHeader = FeatureStateUtils.generateXFeatureHubHeaderFromMap(attributes);
    final String contextSha = FeatureStateUtils.contextSha(newHeader);
    final Future<?> asked = sameContext(edgeService, newHeader);

    if (asked != null) {
      return waitFor(asked);
    }

    // before anything is told of the change: a client that sends the attributes themselves builds its request from them
    givenAttributes = new HashMap<>(attributes);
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

    // a listener told of the change (Stale, with an executor that runs it on this thread) changed the user's context
    // again there and then, and that build has asked for it: this older one is not asked for after it, and what is
    // waited for is the newer one's answer
    final Ask newer = lastAsk;

    if (!Objects.equals(xHeader, newHeader) && newer != null) {
      return waitFor(newer.answer);
    }

    // the connection has the context now (contextChanging above, or the change itself), so a read may refresh
    contextGiven = true;
    final Future<?> change = changeOn(edgeService, newHeader, contextSha);

    return waitFor(change);
  }

  /** What build() gives back: done once the change's answer is, or the limit has passed. */
  private Future<ClientContext> waitFor(@NotNull Future<?> change) {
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
        log.error("[featurehub-sdk] failed to change the context: {}", SafeLog.error(e));
        future.completeExceptionally(e);
        return;
      }

      future.complete(this);
    });

    lastBuild = future;
    return future;
  }
}
