package io.featurehub.client.edge;

import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.utils.JsonText;
import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.sse.model.FeatureStateUpdate;
import java.io.IOException;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;
import org.jetbrains.annotations.NotNull;

/**
 * The request a feature updater makes (featurehub-protocol.yaml featurehub_edge.feature_updates): PUT
 * &lt;host&gt;/features/&lt;apiKey&gt;/&lt;featureKey&gt;, JSON, with the extra headers, and no x-featurehub or
 * sdk_version. Each client sends it and turns the answer into a {@link io.featurehub.client.FeatureUpdateResult}.
 * An updater never retries by itself: an update is a write.
 */
public final class FeatureUpdates {
  /**
   * How long an update may take unless the updater is given another timeout.
   */
  public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

  private FeatureUpdates() {
  }

  public static @NotNull String url(@NotNull FeatureHubConfig config, @NotNull String apiKey,
                                    @NotNull String featureKey) {
    return EdgeRequest.featureUpdateUrl(config, apiKey, featureKey);
  }

  /**
   * The headers to send: the extra headers (never one of the SDK's own protocol headers) and the X-SDK header.
   */
  public static @NotNull Map<String, String> headers(@NotNull FeatureHubConfig config, @NotNull String sdkHeader) {
    final Map<String, String> headers = new LinkedHashMap<>(EdgeRequest.extraHeaders(config));
    headers.put("X-SDK", sdkHeader);
    return headers;
  }

  /**
   * The body: only the fields that are set. A JSON feature's value given as a map or list is sent as its JSON text,
   * as Edge reads a JSON feature's value as text.
   */
  public static @NotNull String body(@NotNull JavascriptObjectMapper mapper, @NotNull FeatureStateUpdate update)
      throws IOException {
    // the object is written here, not by the mapper, as the mapper leaves out empty values and "" is a value
    final StringJoiner body = new StringJoiner(",", "{", "}");
    Object value = update.getValue();

    if (value instanceof Map || value instanceof Collection) {
      value = JsonText.write(mapper, value);
    }

    if (value != null) {
      final String json = mapper.writeValueAsString(value);

      if (json == null) {
        throw new IOException("unable to write the feature's value");
      }

      body.add("\"value\":" + json);
    }

    if (update.getUpdateValue() != null) {
      body.add("\"updateValue\":" + update.getUpdateValue());
    }

    if (update.getLock() != null) {
      body.add("\"lock\":" + update.getLock());
    }

    return body.toString();
  }

}
