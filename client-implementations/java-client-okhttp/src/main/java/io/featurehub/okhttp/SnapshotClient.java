package io.featurehub.okhttp;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.client.EdgeFeatureHubConfig;
import io.featurehub.client.EdgeService;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureHubEnvironment;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.Readiness;
import io.featurehub.client.edge.EdgePolling;
import io.featurehub.client.snapshot.SnapshotPolling;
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
import java.util.Objects;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

/**
 * Fetches features from your own server's snapshots (feature-snapshot-protocol.yaml client) with OKHttp, for a
 * config made with {@link EdgeFeatureHubConfig#forFeaturesUrl(String)}. What each request carries and what each answer
 * means is decided by {@link SnapshotPolling}; this makes the requests.
 */
public class SnapshotClient implements EdgeService {
  private static final Logger log = LoggerFactory.getLogger(SnapshotClient.class);
  /** How long a whole request may take unless FEATUREHUB_POLLING_REQ_TIMEOUT says otherwise. */
  public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

  @NotNull private final InternalFeatureRepository repository;
  @NotNull private final FeatureHubConfig config;
  @NotNull private final OkHttpClient client;
  // made here, so ours to shut down
  private final boolean ownClient;
  @NotNull private final SnapshotPolling polling;

  public SnapshotClient(@Nullable InternalFeatureRepository repository, @NotNull FeatureHubConfig config) {
    this(repository, config, new OkHttpClient.Builder()
      .callTimeout(Duration.ofMillis(FeatureHubEnvironment.pollingRequestTimeoutMs(DEFAULT_TIMEOUT))).build(), true);
  }

  /** With your own OKHttp client: one configured with a proxy, say. It is yours to shut down. */
  public SnapshotClient(@Nullable InternalFeatureRepository repository, @NotNull FeatureHubConfig config,
                        @NotNull OkHttpClient client) {
    this(repository, config, client, false);
  }

  private SnapshotClient(@Nullable InternalFeatureRepository repository, @NotNull FeatureHubConfig config,
                         @NotNull OkHttpClient client, boolean ownClient) {
    this.ownClient = ownClient;
    this.repository = repository != null ? repository : Objects.requireNonNull(config.getInternalRepository());
    this.config = config;
    this.client = client;
    this.polling = new SnapshotPolling(this.repository,
      Objects.requireNonNull(config.getFeaturesUrl(), "the config has no features URL"),
      config.isServerEvaluation(), config::getExtraHeaders, EdgePolling.configuredInterval(config, 0));
  }

  @Override
  public Future<Readiness> poll() {
    final SnapshotPolling.Request request = polling.request();

    if (request == null) {
      return CompletableFuture.completedFuture(repository.getReadiness());
    }

    final Request.Builder builder;

    try {
      builder = new Request.Builder().url(request.url);
    } catch (IllegalArgumentException e) {
      // okhttp refuses the URL, and its error quotes it, so it is a failure like any other (request_url.in_logs)
      polling.failure(request, e);
      return CompletableFuture.completedFuture(repository.getReadiness());
    }

    request.headers.forEach(builder::header);

    final CompletableFuture<Readiness> change = new CompletableFuture<>();

    client.newCall(builder.build()).enqueue(new Callback() {
      @Override
      public void onFailure(@NotNull Call call, @NotNull IOException e) {
        polling.failure(request, e);
        change.complete(repository.getReadiness());
      }

      @Override
      public void onResponse(@NotNull Call call, @NotNull Response response) {
        try (ResponseBody body = response.body()) {
          polling.response(request, response.code(), response.header("ETag"), body == null ? null : body.string());
        } catch (Exception e) {
          polling.failure(request, e);
        } finally {
          change.complete(repository.getReadiness());
        }
      }
    });

    return change;
  }

  @Override
  public long currentInterval() {
    return polling.currentIntervalMs() / 1000;
  }

  @Override
  public long currentIntervalMs() {
    return polling.currentIntervalMs();
  }

  @Override
  public boolean needsContextChange(@Nullable String newHeader, @NotNull String contextSha) {
    return polling.needsContextChange(newHeader);
  }

  @Override
  public void contextChanging(@Nullable String newHeader, @NotNull String contextSha) {
    polling.contextChange(newHeader);
  }

  @Override
  public void contextAttributes(@NotNull Map<String, List<String>> attributes) {
    polling.contextAttributes(attributes);
  }

  @Override
  public @NotNull Future<Readiness> contextChange(@Nullable String newHeader, @NotNull String contextSha) {
    polling.contextChange(newHeader);
    return poll();
  }

  @Override
  public boolean isClientEvaluation() {
    return !config.isServerEvaluation();
  }

  @Override
  public boolean isStopped() {
    return polling.isStopped();
  }

  @Override
  public void close() {
    polling.close();

    if (ownClient) {
      client.dispatcher().executorService().shutdownNow();
    }
  }

  @Override
  public @NotNull FeatureHubConfig getConfig() {
    return config;
  }
}
