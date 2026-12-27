package io.featurehub.client.jersey;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureHubEnvironment;
import io.featurehub.client.FeatureUpdateResult;
import io.featurehub.client.TestApi;
import io.featurehub.client.edge.FeatureUpdates;
import io.featurehub.client.utils.SdkVersion;
import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.sse.model.FeatureStateUpdate;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import java.time.Duration;
import org.glassfish.jersey.client.ClientProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The feature updater, with Jersey: PUT &lt;host&gt;/features/&lt;apiKey&gt;/&lt;featureKey&gt;
 * (featurehub-protocol.yaml featurehub_edge.feature_updates). It never throws for an HTTP status or a network error,
 * and never retries by itself.
 */
public class TestSDKClient implements TestApi {
  private static final Logger log = LoggerFactory.getLogger(TestSDKClient.class);
  private final FeatureService featureService;
  private final FeatureHubConfig config;
  private final JavascriptObjectMapper mapper;
  @Nullable private final Client client;

  public TestSDKClient(FeatureHubConfig config) {
    this(config, FeatureUpdates.DEFAULT_TIMEOUT);
  }

  /**
   * @param timeout - how long an update may take to connect, and then to be answered
   */
  public TestSDKClient(FeatureHubConfig config, @NotNull Duration timeout) {
    this.config = config;
    this.mapper = config.getInternalRepository().getJsonObjectMapper();
    this.client = ClientBuilder.newBuilder()
      .property(ClientProperties.CONNECT_TIMEOUT, FeatureHubEnvironment.intMillis(timeout))
      .property(ClientProperties.READ_TIMEOUT, FeatureHubEnvironment.intMillis(timeout))
      .build();
    this.featureService = new FeatureServiceImpl(client);
  }

  // for tests
  TestSDKClient(FeatureHubConfig config, FeatureService featureService) {
    this.config = config;
    this.mapper = config.getInternalRepository().getJsonObjectMapper();
    this.client = null;
    this.featureService = featureService;
  }

  public @NotNull FeatureUpdateResult setFeatureState(String apiKey, @NotNull String featureKey,
                              @NotNull FeatureStateUpdate featureStateUpdate) {
    try {
      final FeatureService.EdgeResponse response = featureService.put(
        FeatureUpdates.url(config, apiKey, featureKey),
        FeatureUpdates.body(mapper, featureStateUpdate),
        FeatureUpdates.headers(config, SdkVersion.sdkVersionHeader(RestClient.SDK)));

      return FeatureUpdateResult.fromStatus(response.status, response.retryAfter);
    } catch (Exception e) {
      log.warn("[featurehub-sdk] unable to update {}: {}", SafeLog.key(featureKey), SafeLog.error(e));
      return FeatureUpdateResult.networkFailure();
    }
  }

  @Override
  public @NotNull FeatureUpdateResult setFeatureState(@NotNull String featureKey, @NotNull FeatureStateUpdate featureStateUpdate) {
    return setFeatureState(config.apiKey(), featureKey, featureStateUpdate);
  }

  @Override
  public @NotNull FeatureUpdateResult updateFeature(@NotNull String featureKey,
                                                    @NotNull FeatureStateUpdate featureStateUpdate) {
    return setFeatureState(featureKey, featureStateUpdate);
  }

  @Override
  public void close() {
    if (client != null) {
      client.close();
    }
  }
}
