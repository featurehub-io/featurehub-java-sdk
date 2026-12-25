package io.featurehub.okhttp;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.client.EdgeService;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.Readiness;
import io.featurehub.client.edge.EdgePolling;
import io.featurehub.client.edge.EdgeRetryService;
import io.featurehub.client.edge.EdgeRetryer;
import io.featurehub.client.utils.SdkVersion;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

/**
 * Polls FeatureHub Edge with OKHttp. What each request carries and what each answer means is decided by
 * {@link EdgePolling}; this makes the requests.
 */
public class RestClient implements EdgeService {
  private static final Logger log = LoggerFactory.getLogger(RestClient.class);
  @NotNull private final InternalFeatureRepository repository;
  @NotNull private final OkHttpClient client;
  @NotNull private final FeatureHubConfig config;
  @NotNull private final EdgePolling polling;

  public RestClient(@Nullable InternalFeatureRepository repository,
                    @NotNull FeatureHubConfig config, @NotNull EdgeRetryService edgeRetryService, int timeoutInSeconds,
                    boolean amPollingDelegate) {
    if (repository == null) {
      repository = (InternalFeatureRepository) config.getRepository();
    }

    this.repository = repository;
    this.config = config;
    this.client = ProtocolHeaders.last(buildOkHttpClient(edgeRetryService));
    this.polling = new EdgePolling(repository, config, EdgePolling.configuredInterval(config, timeoutInSeconds),
      SdkVersion.sdkVersionHeader("Java-OKHTTP"));
  }

  public RestClient(@NotNull FeatureHubConfig config,
        @NotNull EdgeRetryService edgeRetryService, int timeoutInSeconds) {
    this(null, config, edgeRetryService, timeoutInSeconds, false);
  }

  public RestClient(@NotNull FeatureHubConfig config) {
    this(null, config, EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().rest().build(), 180, false);
  }

  /**
   * This is overrideable so you can make it do what you wish if you wish. OKHttp asks for, and transparently
   * decompresses, gzip responses by itself.
   */
  @NotNull
  protected OkHttpClient buildOkHttpClient(@NotNull EdgeRetryService edgeRetryService) {
    return new OkHttpClient.Builder()
      .connectTimeout(Duration.ofMillis(edgeRetryService.getServerConnectTimeoutMs()))
      .readTimeout(Duration.ofMillis(edgeRetryService.getServerReadTimeoutMs()))
      .build();
  }

  /**
   * Override this method if you wish to add extra things
   *
   * @param requestBuilder
   * @return a Request object ready for use
   */
  protected Request buildRequest(Request.Builder requestBuilder) {
    return requestBuilder.build();
  }

  @Override
  public Future<Readiness> poll() {
    final EdgePolling.Request request = polling.request();

    if (request == null) {
      log.trace("[featurehub-sdk] not polling, polling has stopped");
      return CompletableFuture.completedFuture(repository.getReadiness());
    }

    log.trace("[featurehub-sdk] polling {}", SafeLog.url(request.url));
    final Request.Builder reqBuilder;

    try {
      reqBuilder = new Request.Builder().url(request.url);
    } catch (IllegalArgumentException e) {
      // okhttp refuses the URL, and its error quotes it, so it is a failure like any other (request_url.in_logs)
      polling.failure(request, e);
      return CompletableFuture.completedFuture(repository.getReadiness());
    }

    request.headers.forEach(reqBuilder::header);
    ProtocolHeaders.mark(reqBuilder, request.headers);

    final CompletableFuture<Readiness> change = new CompletableFuture<>();

    client.newCall(buildRequest(reqBuilder)).enqueue(new Callback() {
      @Override
      public void onFailure(@NotNull Call call, @NotNull IOException e) {
        polling.failure(request, e);
        change.complete(repository.getReadiness());
      }

      @Override
      public void onResponse(@NotNull Call call, @NotNull Response response) {
        try (ResponseBody body = response.body()) {
          final String text = body == null ? null : body.string();
          polling.response(request, response.code(), response.header("etag"), text);
        } catch (Exception e) {
          polling.failure(request, e);
        } finally {
          change.complete(repository.getReadiness());
        }
      }
    });

    return change;
  }

  /**
   * Stopped if FeatureHub has told us to stop (a 4xx or a 236) or we have been closed. Polling stops once we are.
   */
  @Override
  public boolean isStopped() {
    return polling.isStopped();
  }

  @Override
  public boolean needsContextChange(@Nullable String newHeader, @NotNull String contextSha) {
    return polling.needsContextChange(newHeader, contextSha);
  }

  @Override
  public void contextChanging(@Nullable String newHeader, @NotNull String contextSha) {
    polling.contextChange(newHeader, contextSha);
  }

  @Override
  public @NotNull Future<Readiness> contextChange(@Nullable String newHeader, @NotNull String contextSha) {
    polling.contextChange(newHeader, contextSha);
    return poll();
  }

  @Override
  public boolean isClientEvaluation() {
    return !config.isServerEvaluation();
  }

  @Override
  public void close() {
    log.info("featurehub client closed.");

    polling.close();
    client.dispatcher().executorService().shutdownNow();
  }

  @Override
  public @NotNull FeatureHubConfig getConfig() {
    return config;
  }

  @Override
  public long currentInterval() {
    return polling.currentIntervalMs() / 1000;
  }

  @Override
  public long currentIntervalMs() {
    return polling.currentIntervalMs();
  }

  // for tests
  @NotNull EdgePolling getPolling() {
    return polling;
  }
}
