package io.featurehub.client;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public interface EdgeService {
  /**
   * called only when the new attribute header has changed
   *
   * @param newHeader - the header to pass to the server if server evaluated
   * @return a completable future when it has actually changed
   */
  @NotNull
  Future<Readiness> contextChange(@Nullable String newHeader, String contextSha);

  /**
   * are we doing client side evaluation?
   * @return
   */
  boolean isClientEvaluation();

  /**
   * Has been stopped for some reason
   * @return true if stopped
   */
  boolean isStopped();

  /**
   * Shut down this service
   */
  void close();

  @NotNull
  FeatureHubConfig getConfig();

  /**
   * @return a future which will be completed when the poll has finished. for SSE this will be the 1st return, for
   * REST it will be the response.
   */
  Future<Readiness> poll();

  /**
   * Only used for REST interfacces, 0 otherwise, and 0 for one-shot calls.
   *
   * @return - current interval which can change based on data sent from server.
   */
  long currentInterval();

  /**
   * @return the current polling interval in milliseconds, which FeatureHub may change (its pollInterval). 0 for
   * streaming, and for polling once.
   */
  default long currentIntervalMs() {
    return currentInterval() * 1000;
  }

  default boolean needsContextChange(String newHeader, String contextSha) {
    return false;
  }

  /**
   * The context has changed, but a request is in flight, and only one is made at a time, so
   * {@link #contextChange(String, String)} will be called for it once that has finished. The answer in flight is for
   * the old context, so must be ignored. A polling client should record the context here, without making a request.
   */
  default void contextChanging(@Nullable String newHeader, String contextSha) {
  }

  /**
   * The attributes of the context about to be given to {@link #contextChange(String, String)}, whose header can't
   * tell a value holding a "," from two values. Only a client that sends the attributes themselves needs them.
   */
  default void contextAttributes(@NotNull Map<String, List<String>> attributes) {
  }

  /**
   * The application has initialised (the config's init()) with a client evaluated key, the first time or again. This
   * makes sure the connection has started, as {@link #contextChange(String, String)} with no header does. A polling
   * client whose requests have all failed, and that has not stopped for good, asks once more: with an interval of 0
   * nothing else would (featurehub-protocol.yaml polling_transport.context_changed.initialised_again).
   */
  default @NotNull Future<Readiness> initialise() {
    return contextChange(null, "0");
  }
}
