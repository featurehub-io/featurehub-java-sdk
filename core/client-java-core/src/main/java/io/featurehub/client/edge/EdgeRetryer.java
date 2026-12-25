package io.featurehub.client.edge;

import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.utils.FeatureStateJson;
import io.featurehub.client.FeatureHubEnvironment;
import io.featurehub.client.FeatureHubValidationException;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.javascript.JavascriptServiceLoader;
import io.featurehub.sse.model.FeatureState;
import io.featurehub.sse.model.SSEResultState;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class EdgeRetryer implements EdgeRetryService {
  private static final Logger log = LoggerFactory.getLogger(EdgeRetryer.class);
  private final ExecutorService executorService;
  /**
   * If we get a server-timeout failure, how long before we try and reconnect. This is the scenario where the server can be connected
   * to, but it is exceeding our READ_TIMEOUT setting. Defaults to 5s.
   */
  private final int serverReadTimeoutMs;
  /**
   * If the server disconnects from us (we get a disconnection error without a bye),  how long to wait? Normally 0.
   */
  private final int serverDisconnectRetryMs;
  /**
   * If the server disconnects from us using a BYE, how long do we wait before a reconnect. Given this is normal behaviour, we normally
   * set this to 0.
   */
  private final int serverByeReconnectMs;
  /**
   * After a BYE or a disconnect, how long we always wait before reconnecting (on top of serverByeReconnectMs or
   * serverDisconnectRetryMs). A stream that is accepted and says bye or drops straight away (e.g. a proxy cutting it
   * after the features) counts as working, so without this we could reconnect in a tight loop. Defaults to 300ms.
   */
  private final int byeBackoffMs;
  /**
   * How long we always wait after a bye or a disconnect before reconnecting, unless told otherwise.
   */
  public static final int DEFAULT_BYE_BACKOFF_MS = 300;
  /**
   * No wait before a reconnection is shorter than this, whatever is configured
   * (featurehub-protocol.yaml streaming.connection_errors.minimums).
   */
  public static final int MINIMUM_RECONNECT_DELAY_MS = 100;
  /**
   * The SSE read timeout unless one is configured: more than the 5 minutes Edge may keep a connection quiet for.
   */
  public static final int DEFAULT_SSE_READ_TIMEOUT_MS = 360_000;
  // how long Edge may keep a stream quiet
  private static final int QUIET_STREAM_MS = 300_000;
  /**
   * How much each consecutive failure multiplies the backoff by, or null for a random amount between 1 and 2.
   */
  @Nullable private final Double backoffGrowth;
  /**
   * A random amount between one and two times this many milliseconds is added to each wait.
   */
  private final int backoffMultiplier;
  private final int maximumBackoffTimeMs;
  // how many times the first wait the next one is: 1 until a failure. Reset on connection threads and grown on our own
  // thread, so volatile.
  private volatile double backoffScale = 1;
  /**
   * if the connectionk attempt to connect fails, how long do we wait before attempting to reconnect
   */
  private final int connectionFailureBackoffTimeMs;
  /**
   * if Edge answers with a status that may go away (a 5xx, say), how long do we wait before attempting to reconnect
   */
  private final int serverErrorBackoffTimeMs;
  /**
   * How many times longer than after a network error we wait after a 5xx, unless told otherwise, so that a failing
   * Edge is not hammered (featurehub-protocol.yaml streaming.connection_errors.backoff).
   */
  private static final int SERVER_ERROR_BACKOFF_FACTOR = 3;
  private final int serverConnectTimeoutMs;
  private final JavascriptObjectMapper mapper = JavascriptServiceLoader.load();

  // if this is set, then we stop recognizing any further requests from the connection,
  // we can get subsequent disconnect statements. We know we cannot reconnect so we just stop.
  // Set on connection threads and read on callers' threads, so volatile.
  private volatile boolean notFoundState = false;
  private volatile boolean stopped = false;
  // reconnects made before the last cancelReconnects() don't reconnect
  private final AtomicLong reconnectGeneration = new AtomicLong();
  // the generation of the reconnect running on this thread, see isReconnectCancelled()
  private final ThreadLocal<Long> reconnecting = new ThreadLocal<>();
  // reconnects that may not have run yet, so they can be cancelled. Guarded by itself.
  private final List<Future<?>> reconnects = new ArrayList<>();

  protected EdgeRetryer(int serverReadTimeoutMs, int serverDisconnectRetryMs, int serverByeReconnectMs,
                        int backoffMultiplier, int maximumBackoffTimeMs, int serverConnectTimeoutMs) {
    // the same bye backoff the builder defaults to, so subclasses written before it existed are protected too
    this(serverReadTimeoutMs, serverDisconnectRetryMs, serverByeReconnectMs, backoffMultiplier, maximumBackoffTimeMs,
      serverConnectTimeoutMs, DEFAULT_BYE_BACKOFF_MS);
  }

  protected EdgeRetryer(int serverReadTimeoutMs, int serverDisconnectRetryMs, int serverByeReconnectMs,
                        int backoffMultiplier, int maximumBackoffTimeMs, int serverConnectTimeoutMs,
                        int byeBackoffMs) {
    this(serverReadTimeoutMs, serverDisconnectRetryMs, serverByeReconnectMs, backoffMultiplier, maximumBackoffTimeMs,
      serverConnectTimeoutMs, byeBackoffMs, null);
  }

  /**
   * @param backoffGrowth - how much each consecutive failure multiplies the backoff by (at least 1), or null for a
   *                      random amount between 1 and 2
   */
  protected EdgeRetryer(int serverReadTimeoutMs, int serverDisconnectRetryMs, int serverByeReconnectMs,
                        int backoffMultiplier, int maximumBackoffTimeMs, int serverConnectTimeoutMs,
                        int byeBackoffMs, @Nullable Double backoffGrowth) {
    this(serverReadTimeoutMs, serverDisconnectRetryMs, serverByeReconnectMs, backoffMultiplier, maximumBackoffTimeMs,
      serverConnectTimeoutMs, byeBackoffMs, backoffGrowth, serverConnectTimeoutMs);
  }

  /**
   * @param initialRetryDelayMs - how long to wait before reconnecting after a first failure
   */
  protected EdgeRetryer(int serverReadTimeoutMs, int serverDisconnectRetryMs, int serverByeReconnectMs,
                        int backoffMultiplier, int maximumBackoffTimeMs, int serverConnectTimeoutMs,
                        int byeBackoffMs, @Nullable Double backoffGrowth, int initialRetryDelayMs) {
    this(serverReadTimeoutMs, serverDisconnectRetryMs, serverByeReconnectMs, backoffMultiplier, maximumBackoffTimeMs,
      serverConnectTimeoutMs, byeBackoffMs, backoffGrowth, initialRetryDelayMs,
      (int) Math.min(Integer.MAX_VALUE, (long) initialRetryDelayMs * SERVER_ERROR_BACKOFF_FACTOR));
  }

  /**
   * @param serverErrorRetryDelayMs - how long to wait before reconnecting after a first 5xx (or 1xx or 3xx)
   */
  protected EdgeRetryer(int serverReadTimeoutMs, int serverDisconnectRetryMs, int serverByeReconnectMs,
                        int backoffMultiplier, int maximumBackoffTimeMs, int serverConnectTimeoutMs,
                        int byeBackoffMs, @Nullable Double backoffGrowth, int initialRetryDelayMs,
                        int serverErrorRetryDelayMs) {
    this.backoffGrowth = backoffGrowth;
    this.serverConnectTimeoutMs = serverConnectTimeoutMs;
    this.serverReadTimeoutMs = serverReadTimeoutMs;
    this.serverDisconnectRetryMs = serverDisconnectRetryMs;
    this.serverByeReconnectMs = serverByeReconnectMs;
    // never a tight reconnect loop after a bye or a disconnect
    this.byeBackoffMs = Math.max(MINIMUM_RECONNECT_DELAY_MS, byeBackoffMs);
    this.backoffMultiplier = backoffMultiplier;
    this.maximumBackoffTimeMs = maximumBackoffTimeMs;

    this.connectionFailureBackoffTimeMs = initialRetryDelayMs;
    this.serverErrorBackoffTimeMs = serverErrorRetryDelayMs;

    executorService = makeExecutorService();
  }

  // broken out for testability, can override with a mock pool
  protected ExecutorService makeExecutorService() {
    return Executors.newFixedThreadPool(1);
  }

  public void edgeResult(@NotNull EdgeConnectionState state, @NotNull EdgeReconnector reConnector) {
    log.trace("[featurehub-sdk] retryer triggered {}", state);
    if (!notFoundState && !stopped && !executorService.isShutdown()) {
      if (state == EdgeConnectionState.SUCCESS) {
        backoffScale = 1;
      } else if (state == EdgeConnectionState.API_KEY_NOT_FOUND) {
        log.warn("[featurehub-sdk] terminal failure attempting to connect to Edge, API KEY does not exist.");
        notFoundState = true;
        stopped = true;
      } else if (state == EdgeConnectionState.FAILURE) {
        log.warn("[featurehub-sdk] terminal failure attempting to connect to Edge, no permission.");
        notFoundState = true;
        stopped = true;
      } else if (state == EdgeConnectionState.SERVER_WAS_DISCONNECTED) {
        reconnectAfter(reConnector, () -> {
          if (byeBackoffMs > 0 && !pause(byeBackoffMs)) {
            return; // cancelled
          }

          if (serverDisconnectRetryMs > 0) {
            backoff(serverDisconnectRetryMs, true);
          }
        });
      } else if (state == EdgeConnectionState.SERVER_SAID_BYE) {
        reconnectAfter(reConnector, () -> {
          if (byeBackoffMs > 0 && !pause(byeBackoffMs)) {
            return; // cancelled
          }

          if (serverByeReconnectMs > 0) {
            backoff(serverByeReconnectMs, false);
          }
        });
      } else if (state == EdgeConnectionState.SERVER_READ_TIMEOUT) {
        reconnectAfter(reConnector, () -> backoff(serverReadTimeoutMs, true));
      } else if (state == EdgeConnectionState.CONNECTION_FAILURE) {
        reconnectAfter(reConnector, () -> backoff(connectionFailureBackoffTimeMs, true));
      } else if (state == EdgeConnectionState.SERVER_ERROR) {
        reconnectAfter(reConnector, () -> backoff(serverErrorBackoffTimeMs, true));
      }
    }
  }

  /**
   * Reconnects once we have backed off, unless the reconnect is cancelled in the meantime.
   */
  private void reconnectAfter(@NotNull EdgeReconnector reConnector, @NotNull Runnable backoff) {
    final long generation = reconnectGeneration.get();

    final Future<?> reconnect = executorService.submit(() -> {
      backoff.run();

      // interrupted while backing off: cancelled, or we have been closed
      if (!Thread.currentThread().isInterrupted() && generation == reconnectGeneration.get()) {
        // the client checks again while claiming the connection, as we may be cancelled once we have got this far
        reconnecting.set(generation);

        try {
          reConnector.reconnect();
        } finally {
          reconnecting.remove();
        }
      }
    });

    if (reconnect != null) {
      synchronized (reconnects) {
        reconnects.removeIf(Future::isDone);
        reconnects.add(reconnect);
      }
    }
  }

  @Override
  public boolean isReconnectCancelled() {
    final Long generation = reconnecting.get();
    return generation != null && generation != reconnectGeneration.get();
  }

  /**
   * Stops any reconnects that are waiting, including one that is backing off. Our executor has a single thread, so if
   * we let a cancelled reconnect sleep out its backoff, any later reconnect would be held up behind it.
   */
  @Override
  public void cancelReconnects() {
    reconnectGeneration.incrementAndGet();

    synchronized (reconnects) {
      reconnects.forEach(r -> r.cancel(true));
      reconnects.clear();
    }
  }

  @Override
  public void edgeConfigInfo(String config) {
    try {
      Map<String, Object> data = mapper.readMapValue(config);

      // its presence alone means stale, whatever the value
      if (data.containsKey("edge.stale")) {
        stopped = true; // never reconnect
      }
    } catch (IOException e) {
      // ignored
    }

  }

  @Override
  public @Nullable SSEResultState fromValue(String name) {
    try {
      return SSEResultState.fromValue(name);
    } catch (Exception e) {
      return null; // ok to have unrecognized values
    }
  }

  @Override
  public void convertSSEState(@NotNull SSEResultState state, String data,
                              @NotNull InternalFeatureRepository repository, UUID environmentId) {
    try {
      if (data != null) {
        if (state == SSEResultState.FEATURES) {
          List<FeatureState> features = FeatureStateJson.readFeatures(repository.getJsonObjectMapper(), data);
          features.forEach(f -> f.setEnvironmentId(environmentId));
          repository.updateFeatures(features, "streaming");
        } else {
          if (state == SSEResultState.FEATURE) {
            FeatureState fs = FeatureStateJson.readFeature(repository.getJsonObjectMapper(), data);
            fs.setEnvironmentId(environmentId);
            repository.updateFeature(fs, "streaming");
          } else if (state == SSEResultState.DELETE_FEATURE) {
            FeatureState fs = repository.getJsonObjectMapper().readValue(data, FeatureState.class);
            fs.setEnvironmentId(environmentId);
            repository.deleteFeature(fs, "streaming");
          }
        }
      }

      if (state == SSEResultState.FAILURE) {
        // the key is rejected: a permanent failure (Failed before features, Stale after)
        repository.notify(SSEResultState.FAILURE, "streaming");
      }
    } catch (IOException jpe) {
      throw new RuntimeException("JSON failed", jpe);
    }
  }

  public void close() {
    executorService.shutdownNow();
  }

  @Override
  public ExecutorService getExecutorService() {
    return executorService;
  }

  @Override
  public int getServerReadTimeoutMs() {
    return serverReadTimeoutMs;
  }

  @Override
  public int getServerConnectTimeoutMs() {
    return serverConnectTimeoutMs;
  }

  /**
   * @return how long we wait before reconnecting after a first failure
   */
  public int getInitialRetryDelayMs() {
    return connectionFailureBackoffTimeMs;
  }

  /**
   * @return how long we wait before reconnecting after a first 5xx (or 1xx or 3xx)
   */
  public int getServerErrorRetryDelayMs() {
    return serverErrorBackoffTimeMs;
  }

  @Override
  public int getServerDisconnectRetryMs() {
    return serverDisconnectRetryMs;
  }

  @Override
  public int getServerByeReconnectMs() {
    return serverByeReconnectMs;
  }

  /**
   * @return how long we always wait after a bye or a disconnect before reconnecting
   */
  public int getByeBackoffMs() {
    return byeBackoffMs;
  }

  @Override
  public int getMaximumBackoffTimeMs() {
    return maximumBackoffTimeMs;
  }

  @Override
  public int getCurrentBackoffMultiplier() {
    return (int) Math.min(Integer.MAX_VALUE, backoffMultiplier * backoffScale);
  }

  @Override
  public int getBackoffMultiplier() {
    return backoffMultiplier;
  }

  @Override
  public boolean isNotFoundState() {
    return notFoundState;
  }

  /**
   * @return true if we will never reconnect: told to stop (e.g. a bad API key or edge.stale), or closed
   */
  @Override
  public boolean isStopped() {
    return stopped || executorService.isShutdown();
  }

  // holds the thread for a specific period of time and then returns
  // while setting the next backoff incase we come back
  protected void backoff(int baseTime, boolean adjustBackoff) {
    // base * growth^(failures - 1), capped (featurehub-protocol.yaml streaming.connection_errors.backoff)
    final int wait = (int) Math.min(maximumBackoffTimeMs, baseTime * backoffScale);

    if (!pause(calculateBackoff(wait, backoffMultiplier))) {
      // the reconnect was cancelled, it never happened so it mustn't make later backoffs any longer
      return;
    }

    if (adjustBackoff) {
      // it only has to reach the maximum, so don't let it grow for ever
      backoffScale = Math.min(Integer.MAX_VALUE, backoffScale * nextGrowth());
    }
  }

  /**
   * @return false if we were interrupted, i.e. the reconnect was cancelled (see cancelReconnects)
   */
  private boolean pause(long ms) {
    try {
      Thread.sleep(ms);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private double nextGrowth() {
    return backoffGrowth == null ? 1 + Math.random() : backoffGrowth;
  }

  /**
   * @param baseTime - how long to wait
   * @param backoff - a random amount between one and two times this is added, so clients don't all reconnect at once
   */
  public long calculateBackoff(int baseTime, int backoff) {
    final long randomBackoff = baseTime + (long) ((1 + Math.random()) * backoff);

    // capped at the maximum, but never a tight reconnect loop, whatever is configured
    final long finalBackoff = Math.max(MINIMUM_RECONNECT_DELAY_MS,
      randomBackoff > maximumBackoffTimeMs ? maximumBackoffTimeMs : randomBackoff);

    log.trace("[featurehub-sdk] backing off {}", finalBackoff);

    return finalBackoff;
  }

  /**
   * @deprecated the whole wait grows with each consecutive failure now, so this is not used
   */
  @Deprecated
  public int newBackoff(int currentBackoff) {
    int backoff = (int) (nextGrowth() * currentBackoff);

    if (backoff < 2) {
      backoff = 3;
    }

    return backoff;
  }

  private enum EdgeRetryerClientType {
    NONE, SSE, REST
  }

  public static final class EdgeRetryerBuilder {
    private int serverSseReadTimeoutMs;
    private int serverRestReadTimeoutMs;
    private int serverDisconnectRetryMs;
    private int serverByeReconnectMs;
    private int byeBackoffMs;
    private int backoffMultiplier;
    private int maximumBackoffTimeMs;
    private int serverConnectTimeoutMs;
    @Nullable private Integer initialRetryDelayMs;
    @Nullable private Integer serverErrorRetryDelayMs;
    @Nullable private Double backoffGrowth;

    private EdgeRetryerClientType clientType = EdgeRetryerClientType.NONE;

    /**
     * Defaults come from the environment variables every server-side FeatureHub SDK reads
     * (featurehub-protocol.yaml providers.environment_variables), then from the older featurehub.edge.* settings,
     * then the defaults below. Anything set on the builder wins over all of them.
     */
    private EdgeRetryerBuilder() {
      // 5s by default, shouldn't be longer than that just to connect
      serverConnectTimeoutMs = envOr(FeatureHubEnvironment.SSE_CONNECT_TIMEOUT,
        "featurehub.edge.server-connect-timeout-ms", "5000");
      // more than 5 minutes: Edge may keep a stream quiet that long before saying bye
      serverSseReadTimeoutMs = envOr(FeatureHubEnvironment.SSE_READ_TIMEOUT,
        "featurehub.edge.server-sse-read-timeout-ms", Integer.toString(DEFAULT_SSE_READ_TIMEOUT_MS));
      serverRestReadTimeoutMs = envOr(FeatureHubEnvironment.POLLING_REQ_TIMEOUT,
        "featurehub.edge.server-rest-read-timeout-ms", "150000");

      serverDisconnectRetryMs = propertyOrEnv("featurehub.edge.server-disconnect-retry-ms",
        "0"); // immediately try and reconnect if disconnected
      serverByeReconnectMs = propertyOrEnv("featurehub.edge.server-by-reconnect-ms",
        "0");
      // always wait a little after a bye or a disconnect, so a stream that ends straight away can't have us reconnect
      // in a loop
      byeBackoffMs = propertyOrEnv("featurehub.edge.bye-backoff-ms", Integer.toString(DEFAULT_BYE_BACKOFF_MS));
      backoffMultiplier = propertyOrEnv("featurehub.edge.backoff-multiplier", "10");
      maximumBackoffTimeMs = envOr(FeatureHubEnvironment.SSE_MAX_RETRY_DELAY, "featurehub.edge.maximum-backoff-ms",
        "30000");

      final Duration initial = FeatureHubEnvironment.durationOrWarn(FeatureHubEnvironment.SSE_INITIAL_RETRY_DELAY);
      initialRetryDelayMs = initial == null ? null : FeatureHubEnvironment.intMillis(initial);
      backoffGrowth = FeatureHubEnvironment.backoffMultiplier();
    }

    private int propertyOrEnv(@NotNull String name, String defaultVal) {
      return Integer.parseInt(FeatureHubConfig.getConfig(name, defaultVal));
    }

    private int envOr(@NotNull String variable, @NotNull String legacyName, @NotNull String defaultVal) {
      final Duration duration = FeatureHubEnvironment.durationOrWarn(variable);
      return duration == null ? propertyOrEnv(legacyName, defaultVal) :
        FeatureHubEnvironment.intMillis(duration);
    }

    public static EdgeRetryerBuilder anEdgeRetrier() {
      return new EdgeRetryerBuilder();
    }

    public EdgeRetryerBuilder withServerConnectTimeoutMs(int serverConnectTimeoutMs) {
      this.serverConnectTimeoutMs = serverConnectTimeoutMs;
      return this;
    }

    /**
     * How long to wait before reconnecting after a first failure; each consecutive failure waits longer, up to the
     * maximum. Defaults to the connect timeout.
     */
    public EdgeRetryerBuilder withInitialRetryDelayMs(int initialRetryDelayMs) {
      this.initialRetryDelayMs = initialRetryDelayMs;
      return this;
    }

    /**
     * How long to wait before reconnecting after a first failure in which Edge did answer, but with a status that may
     * go away (a 5xx, say). Defaults to 3 times the wait after any other failure.
     */
    public EdgeRetryerBuilder withServerErrorRetryDelayMs(int serverErrorRetryDelayMs) {
      this.serverErrorRetryDelayMs = serverErrorRetryDelayMs;
      return this;
    }

    /**
     * How much each consecutive failure multiplies the backoff by: at least 1. By default a random amount between 1
     * and 2.
     */
    public EdgeRetryerBuilder withBackoffGrowth(double backoffGrowth) {
      if (backoffGrowth < 1) {
        throw new FeatureHubValidationException("the backoff growth must be at least 1");
      }

      this.backoffGrowth = backoffGrowth;
      return this;
    }

    public EdgeRetryerBuilder withServerDisconnectRetryMs(int serverDisconnectRetryMs) {
      this.serverDisconnectRetryMs = serverDisconnectRetryMs;
      return this;
    }

    public EdgeRetryerBuilder withServerByeReconnectMs(int serverByeReconnectMs) {
      this.serverByeReconnectMs = serverByeReconnectMs;
      return this;
    }

    public EdgeRetryerBuilder withByeBackoffMs(int byeBackoffMs) {
      this.byeBackoffMs = byeBackoffMs;
      return this;
    }

    public EdgeRetryerBuilder withBackoffFactorMs(int backoffFactorMs) {
      this.backoffMultiplier = backoffFactorMs;
      return this;
    }

    /**
     * The longest wait between reconnection attempts.
     */
    public EdgeRetryerBuilder withMaximumBackoffTimeMs(int maximumBackoffTimeMs) {
      this.maximumBackoffTimeMs = maximumBackoffTimeMs;
      return this;
    }

    /**
     * The read timeout of a stream: it should be more than 5 minutes, as Edge may keep a stream quiet that long.
     */
    public EdgeRetryerBuilder withSseReadTimeoutTimeMs(int ms) {
      this.serverSseReadTimeoutMs = ms;
      return this;
    }

    public EdgeRetryerBuilder withRestReadTimeoutTimeMs(int ms) {
      this.serverRestReadTimeoutMs = ms;
      return this;
    }

    public EdgeRetryerBuilder sse() {
      this.clientType = EdgeRetryerClientType.SSE;
      return this;
    }

    public EdgeRetryerBuilder rest() {
      this.clientType = EdgeRetryerClientType.REST;
      return this;
    }

    public EdgeRetryer build() {
      if (clientType == EdgeRetryerClientType.NONE) {
        throw new RuntimeException("FeatureHub Retryer does not know what read timeout to use");
      }

      if (clientType == EdgeRetryerClientType.SSE && serverSseReadTimeoutMs > 0 &&
          serverSseReadTimeoutMs <= QUIET_STREAM_MS) {
        log.warn("[featurehub-sdk] the SSE read timeout of {}ms is 5 minutes or less: FeatureHub Edge may keep a stream " +
          "quiet for up to 5 minutes, and each time it does the stream will time out and be counted as a failure. " +
          "Use more than 5 minutes.", serverSseReadTimeoutMs);
      }

      final int initial = initialRetryDelayMs == null ? serverConnectTimeoutMs : initialRetryDelayMs;

      return new EdgeRetryer(clientType == EdgeRetryerClientType.SSE ? serverSseReadTimeoutMs : serverRestReadTimeoutMs,
        serverDisconnectRetryMs, serverByeReconnectMs, backoffMultiplier, maximumBackoffTimeMs, serverConnectTimeoutMs,
        byeBackoffMs, backoffGrowth, initial, serverErrorRetryDelayMs != null ? serverErrorRetryDelayMs :
        (int) Math.min(Integer.MAX_VALUE, (long) initial * SERVER_ERROR_BACKOFF_FACTOR));
    }
  }
}
