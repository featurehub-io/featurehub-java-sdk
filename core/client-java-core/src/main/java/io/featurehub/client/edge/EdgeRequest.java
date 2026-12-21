package io.featurehub.client.edge;

import io.featurehub.client.FeatureHubConfig;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * How every client builds its requests to FeatureHub Edge (featurehub-protocol.yaml featurehub_edge): the URLs, with
 * their query parameters in a fixed order so a CDN in front of Edge sees equal requests as equal URLs, and the extra
 * headers the application configured, which never replace the SDK's own protocol headers.
 */
public final class EdgeRequest {
  /**
   * The Edge wire-protocol generation this SDK implements (featurehub_edge.sdk_version): Last-Event-ID and quiet
   * connections, pollInterval, and rollout strategies by rollout-strategies.yaml 2.0.0. Fixed by the SDK.
   */
  public static final String SDK_VERSION = "2";

  private static final Set<String> OWN_PARAMETERS =
    new HashSet<>(Arrays.asList("apikey", "contextsha", "sdk_version", "xfeaturehub"));
  private static final Set<String> PROTOCOL_HEADERS =
    new HashSet<>(Arrays.asList("x-featurehub", "if-none-match", "last-event-id"));

  private EdgeRequest() {
  }

  /**
   * GET &lt;host&gt;/features?apiKey=&lt;key&gt;[&amp;apiKey=...]&amp;contextSha=&lt;sha&gt;&amp;sdk_version=2
   */
  public static @NotNull String pollingUrl(@NotNull FeatureHubConfig config, @NotNull String contextSha) {
    final StringBuilder url = new StringBuilder(config.baseUrl()).append("/features?");
    appendHostQuery(url, config.baseUrlQuery());

    url.append(config.apiKeys().stream().map(k -> "apiKey=" + k).collect(Collectors.joining("&")));
    url.append("&contextSha=").append(contextSha);
    url.append("&sdk_version=").append(SDK_VERSION);

    return url.toString();
  }

  /**
   * &lt;host&gt;/features/&lt;key&gt;?contextSha=&lt;sha&gt;&amp;sdk_version=2
   */
  public static @NotNull String streamingUrl(@NotNull FeatureHubConfig config, @NotNull String contextSha) {
    final StringBuilder url = new StringBuilder(config.baseUrl()).append("/features/").append(config.apiKey()).append('?');
    appendHostQuery(url, config.baseUrlQuery());

    url.append("contextSha=").append(contextSha);
    url.append("&sdk_version=").append(SDK_VERSION);

    return url.toString();
  }

  /**
   * PUT &lt;host&gt;/features/&lt;apiKey&gt;/&lt;featureKey&gt;: the API key as it is (its / are path separators, as
   * in streaming) and the feature key encoded as a path segment; a query string the host carries is kept after the
   * path. No sdk_version: an update is not cached (featurehub_edge.feature_updates).
   */
  public static @NotNull String featureUpdateUrl(@NotNull FeatureHubConfig config, @NotNull String apiKey,
                                                 @NotNull String featureKey) {
    final String url = config.baseUrl() + "/features/" + apiKey + "/" + encodePathSegment(featureKey);
    final String query = config.baseUrlQuery();

    return query == null || query.isEmpty() ? url : url + "?" + query;
  }

  /**
   * A host's own query string comes first, without any parameter of the SDK's own name, so each is sent once
   * (featurehub_edge.query_parameters.host_query).
   */
  private static void appendHostQuery(@NotNull StringBuilder url, @Nullable String query) {
    if (query == null || query.isEmpty()) {
      return;
    }

    final String kept = Arrays.stream(query.split("&"))
      .filter(p -> !p.isEmpty())
      .filter(p -> {
        final int eq = p.indexOf('=');
        final String name = (eq < 0 ? p : p.substring(0, eq)).toLowerCase(Locale.ROOT);
        return !OWN_PARAMETERS.contains(name);
      })
      .collect(Collectors.joining("&"));

    if (!kept.isEmpty()) {
      url.append(kept).append('&');
    }
  }

  /**
   * The extra headers to send: all the application configured except any named x-featurehub, If-None-Match or
   * Last-Event-ID (in any case), which are the SDK's own protocol headers and are never taken from the application
   * (featurehub_edge.extra_headers.precedence).
   */
  public static @NotNull Map<String, String> extraHeaders(@NotNull FeatureHubConfig config) {
    final Map<String, String> configured = config.getExtraHeaders();

    if (configured == null || configured.isEmpty()) {
      return Collections.emptyMap();
    }

    final Map<String, String> headers = new LinkedHashMap<>();

    configured.forEach((name, value) -> {
      if (name != null && value != null && !isProtocolHeader(name)) {
        headers.put(name, value);
      }
    });

    return headers;
  }

  public static boolean isProtocolHeader(@NotNull String name) {
    return PROTOCOL_HEADERS.contains(name.toLowerCase(Locale.ROOT));
  }

  /**
   * Encodes a feature key as a URL path segment: everything but the RFC 3986 unreserved characters as %XX.
   */
  static @NotNull String encodePathSegment(@NotNull String segment) {
    final StringBuilder encoded = new StringBuilder();

    for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
      final int c = b & 0xff;

      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
        c == '-' || c == '_' || c == '.' || c == '~') {
        encoded.append((char) c);
      } else {
        encoded.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
          .append(Character.toUpperCase(Character.forDigit(c & 0x0f, 16)));
      }
    }

    return encoded.toString();
  }
}
