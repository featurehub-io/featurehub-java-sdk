package io.featurehub.okhttp;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureUpdateResult;
import io.featurehub.client.TestApi;
import io.featurehub.client.edge.FeatureUpdates;
import io.featurehub.client.utils.SdkVersion;
import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.sse.model.FeatureStateUpdate;
import java.io.IOException;
import java.time.Duration;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The feature updater, with OKHttp: PUT &lt;host&gt;/features/&lt;apiKey&gt;/&lt;featureKey&gt;
 * (featurehub-protocol.yaml featurehub_edge.feature_updates). It never throws for an HTTP status or a network error,
 * and never retries by itself.
 */
public class TestClient implements TestApi {
  private static final Logger log = LoggerFactory.getLogger(TestClient.class);
  private static final MediaType JSON = MediaType.get("application/json");
  private final FeatureHubConfig config;
  private final OkHttpClient client;
  private final JavascriptObjectMapper mapper;
  private final Duration timeout;

  public TestClient(FeatureHubConfig config) {
    this(config, FeatureUpdates.DEFAULT_TIMEOUT);
  }

  /**
   * @param timeout - how long an update may take, from the request to the whole response
   */
  public TestClient(FeatureHubConfig config, @NotNull Duration timeout) {
    this.config = config;
    this.timeout = timeout;
    this.client = buildOkHttpClient();
    this.mapper = config.getInternalRepository().getJsonObjectMapper();
  }

  @Override
  public @NotNull FeatureUpdateResult setFeatureState(String apiKey, @NotNull String featureKey,
                                                      @NotNull FeatureStateUpdate featureStateUpdate) {
    final String data;

    try {
      data = FeatureUpdates.body(mapper, featureStateUpdate);
    } catch (IOException e) {
      log.error("[featurehub-sdk] unable to write the update for {}: {}", SafeLog.key(featureKey), SafeLog.error(e));
      return FeatureUpdateResult.networkFailure();
    }

    final String url = FeatureUpdates.url(config, apiKey, featureKey);
    log.trace("[featurehub-sdk] feature update url: {}", SafeLog.url(url));

    final Request.Builder reqBuilder;

    try {
      reqBuilder = createRequestBuilder().url(url).put(RequestBody.create(data, JSON));
    } catch (IllegalArgumentException e) {
      // okhttp refuses the URL, and its error quotes it (request_url.in_logs)
      log.warn("[featurehub-sdk] unable to update {}: {}", SafeLog.key(featureKey), SafeLog.error(e));
      return FeatureUpdateResult.networkFailure();
    }

    FeatureUpdates.headers(config, SdkVersion.sdkVersionHeader("Java-OKHTTP")).forEach(reqBuilder::header);

    try (Response response = client.newCall(reqBuilder.build()).execute()) {
      return FeatureUpdateResult.fromStatus(response.code(), response.header("Retry-After"));
    } catch (IOException e) {
      log.warn("[featurehub-sdk] unable to update {}: {}", SafeLog.key(featureKey), SafeLog.error(e));
      return FeatureUpdateResult.networkFailure();
    }
  }

  /**
   * This is overrideable so you can create your own requestbuilder.
   */
  protected Request.Builder createRequestBuilder() {
    return new Request.Builder();
  }

  /**
   * This is overrideable so you can create your own okhttpclient.
   */
  @NotNull
  protected OkHttpClient buildOkHttpClient() {
    return new OkHttpClient.Builder()
      .callTimeout(timeout)
      .build();
  }

  @Override
  public @NotNull FeatureUpdateResult setFeatureState(@NotNull String featureKey,
                                                      @NotNull FeatureStateUpdate featureStateUpdate) {
    return setFeatureState(config.apiKey(), featureKey, featureStateUpdate);
  }

  @Override
  public @NotNull FeatureUpdateResult updateFeature(@NotNull String featureKey,
                                                    @NotNull FeatureStateUpdate featureStateUpdate) {
    return setFeatureState(featureKey, featureStateUpdate);
  }

  @Override
  public void close() {
    client.dispatcher().executorService().shutdown();
  }
}
