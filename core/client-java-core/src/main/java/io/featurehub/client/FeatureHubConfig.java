package io.featurehub.client;

import io.featurehub.client.usage.UsageEvent;
import io.featurehub.client.usage.UsagePlugin;
import io.featurehub.javascript.JavascriptObjectMapper;
import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public interface FeatureHubConfig {

  static @Nullable String getConfig(@NotNull String name)  {
    String val = System.getenv(name);
    if (val == null) {
      val = System.getProperty(name);

      if (val == null) {
        val = System.getenv(name.toUpperCase());
        if (val == null) {
          val = System.getenv(name.toUpperCase().replace('.', '_').replace('-', '_'));
        }
      }
    }

    return val;
  }

  static String getRequiredConfig(@NotNull String name) {
    String val = getConfig(name);

    if (val == null) {
      throw new RuntimeException(String.format("Required configuration `%s` is missing!", name));
    }

    return val;
  }

  static @NotNull String getConfig(@NotNull String name, @NotNull String defaultVal) {
    String val = getConfig(name);

    return val == null ? defaultVal : val;
  }

  /**
   * What is the fully deconstructed URL for the server?
   */
  @NotNull String getRealtimeUrl();

  @NotNull String apiKey();
  @NotNull List<@NotNull String> apiKeys();

  @NotNull String baseUrl();

  /**
   * @return the query string the configured Edge URL carried, if any, which is kept in front of the SDK's own query
   * parameters on every request to Edge
   */
  /**
   * Your own server's features URL (feature-snapshot-protocol.yaml client), when this config fetches its features
   * from there instead of FeatureHub: see {@link EdgeFeatureHubConfig#forFeaturesUrl(String)}. Null otherwise.
   */
  default @Nullable String getFeaturesUrl() {
    return null;
  }

  default @Nullable String baseUrlQuery() {
    return null;
  }

  /**
   * Adds a header to send with every request to Edge: each poll, and each streaming connection and reconnection (for
   * example for an API gateway, a proxy in front of Edge, extra authentication or tracing). The SDK's own protocol
   * headers (x-featurehub, If-None-Match and Last-Event-ID, in any case) are never taken from here.
   *
   * @param name - the header's name
   * @param value - its value
   * @return this config
   */
  default FeatureHubConfig header(@NotNull String name, @NotNull String value) {
    throw new UnsupportedOperationException("extra headers are not supported by this configuration");
  }

  /**
   * @return the extra headers to send with every request to Edge, as configured
   */
  default @NotNull Map<String, String> getExtraHeaders() {
    return Collections.emptyMap();
  }

  /**
   * If you are using a client evaluated feature context, this will initialise the service and block until
   * the provided timeout or until you have received your first set of features. Server Evaluated contexts
   * should not use it because it needs to re-request data from the server each time you change your context.
   */
  void init(long timeout, TimeUnit unit);

  /**
   * If you are using a client evaluated feature context, this will initialise the service and block until
   * you have received your first set of features. Server Evaluated contexts should not use it because it needs
   * to re-request data from the server each time you change your context.
   */
  Future<ClientContext> init();

  /**
   * The API Key indicates this is going to be server based evaluation
   */
  boolean isServerEvaluation();

  /**
   * returns a new context using the default edge provider and repository
   *
   * @return a new context
   */
  @NotNull ClientContext newContext();

  static boolean sdkKeyIsClientSideEvaluated(Collection<String> sdkKey) {
    return sdkKey.stream().anyMatch(key -> key != null && key.contains("*"));
  }

  FeatureHubConfig setRepository(FeatureRepository repository);
  @Nullable FeatureRepository getRepository();
  @Nullable InternalFeatureRepository getInternalRepository();

  FeatureHubConfig setEdgeService(Supplier<EdgeService> edgeService);
  @Nullable Supplier<EdgeService> getEdgeService();

  /**
   * Returns true if {@link #close()} has been called on this config.
   */
  default boolean isClosed() { return false; }

  /**
   * True in read-only mode (feature-store.yaml read_only): the features come from a shared store alone, which only
   * reads, and there is no FeatureHub connection.
   */
  default boolean isReadOnly() { return false; }

  /**
   * A shared store (a Redis store, say) in read-only mode calls this once it has attached. A read-only config needs
   * one, as nothing else gives it features, and closes it when it closes: the store follows none of the repository's
   * updates, so the repository does not know of it.
   */
  default void sharedStoreAttached(@NotNull RawUpdateFeatureListener store) {}

  /**
   * Allows you to specify a readyness listener to trigger every time the repository goes from
   * being in any way not reaay, to ready.
   * @param readinessListener
   */
  @NotNull RepositoryEventHandler addReadinessListener(@NotNull Consumer<Readiness> readinessListener);

  /**
   * Allows you to register a value interceptor
   * @param allowLockOverride
   * @param interceptor
   */
  @Deprecated
  FeatureHubConfig registerValueInterceptor(boolean allowLockOverride, @NotNull FeatureValueInterceptor interceptor);
  FeatureHubConfig registerValueInterceptor(@NotNull ExtendedFeatureValueInterceptor interceptor);
  FeatureHubConfig registerRawUpdateFeatureListener(@NotNull RawUpdateFeatureListener listener);

  FeatureHubConfig registerUsagePlugin(@NotNull UsagePlugin plugin);

  /**
   * Allows you to query the state of the repository's readyness - such as in a heartbeat API
   * @return
   */
  @NotNull Readiness getReadiness();

  /**
   * @return true once the connection to FeatureHub has permanently failed (e.g. the API key was rejected). See
   * {@link FeatureRepository#isConnectionFailed()}.
   */
  boolean isConnectionFailed();

  /**
   * @return true once FeatureHub has said the environment is stale and will send no further updates. See
   * {@link FeatureRepository#isEnvironmentStale()}.
   */
  boolean isEnvironmentStale();

  /**
   * Listens for the connection stopping for good: the connection failing, or the environment going stale. Each is
   * told once for each connection, and only if it is still true when its turn comes; a listener added after one has
   * happened is told at once. A connection made in place of a stopped one (after closeEdge()) is not stopped, and can
   * have events of its own. See
   * {@link FeatureRepository#addConnectionEventListener(Consumer)}.
   */
  @NotNull RepositoryEventHandler addConnectionEventListener(@NotNull Consumer<ConnectionEvent> listener);

  /**
   * Returns true if the repository is in the Ready state.
   */
  default boolean isReady() { return getReadiness() == Readiness.Ready; }

  /**
   * Blocks until the features have arrived, the connection has failed without any, or the timeout elapses. Features
   * whose connection has since stopped for good (Stale) count as arrived.
   * Calls poll() on the edge service to trigger an initial data fetch, then
   * rechecks readiness every 200 ms.
   *
   * @param timeout maximum time to wait
   * @param unit    time unit for the timeout
   * @return true if the features arrived within the timeout, false if it elapsed, the connection failed or the thread
   * was interrupted
   */
  boolean waitForReady(long timeout, TimeUnit unit);

  /**
   * As {@link #waitForReady(long, TimeUnit)}, for at most 10 seconds.
   * Returns false if the thread is interrupted.
   */
  default boolean waitForReady() { return waitForReady(10, TimeUnit.SECONDS); }

  /**
   * Allows you to override how your config will be deserialized when "getJson" is called.
   *
   * @param jsonConfigObjectMapper - a Jackson ObjectMapper
   */
  FeatureHubConfig setJsonConfigObjectMapper(JavascriptObjectMapper jsonConfigObjectMapper);

  /**
   * You should use this close if you are using a client evaluated key and wish to close the connection to the remote
   * server cleanly
   */
  void close();

  /**
   * Closes the connection but not the config, to change the connection mode, say. Contexts carry on with the next
   * connection, which {@link #init()}, {@link #newContext()} or (when polling passively) a flag read makes. With a
   * server evaluated key it is still for the same user (featurehub-protocol.yaml transport.replaced_connection
   * .what_reconnects, providers.context_change.single_context.one_user_enforced.afterwards).
   */
  void closeEdge();

  FeatureHubConfig streaming();

  /**
   * Polls Edge actively. The interval comes from FEATUREHUB_CONNECT_INTERVAL if it is set, otherwise it is 180
   * seconds.
   */
  FeatureHubConfig restActive();

  /**
   * Polls Edge actively, waiting this long after each poll finishes before the next. 0 polls once and stops; any
   * other interval must be at least 5 seconds.
   *
   * @throws FeatureHubValidationException if the interval is negative or between 0 and 5 seconds
   */
  FeatureHubConfig restActive(int intervalInSeconds);

  /**
   * As {@link #restActive(int)}, with the interval as a duration.
   */
  default FeatureHubConfig restActive(@NotNull Duration interval) {
    throw new UnsupportedOperationException("not supported by this configuration");
  }

  /**
   * Polls Edge passively: when features are evaluated, if the last poll is older than this. 0 polls once and stops;
   * any other interval must be at least 5 seconds.
   *
   * @throws FeatureHubValidationException if the interval is negative or between 0 and 5 seconds
   */
  FeatureHubConfig restPassive(int cacheTimeoutInSeconds);

  /**
   * As {@link #restPassive(int)}, with the interval as a duration.
   */
  default FeatureHubConfig restPassive(@NotNull Duration interval) {
    throw new UnsupportedOperationException("not supported by this configuration");
  }

  /**
   * Polls Edge passively. The interval comes from FEATUREHUB_CONNECT_INTERVAL if it is set, otherwise it is 180
   * seconds.
   */
  FeatureHubConfig restPassive();

  /**
   * @return the configured poll interval (once the mode has been chosen), or null when streaming
   */
  default @Nullable Duration getPollInterval() {
    return null;
  }

  FeatureHubConfig recordUsageEvent(UsageEvent event);

  /**
   * Gets the EnvironmentID of the
   * @return
   */
  UUID getEnvironmentId();

  default void setEdgeSupplierFactory(FeatureHubClientFactory factory) {
  }
}
