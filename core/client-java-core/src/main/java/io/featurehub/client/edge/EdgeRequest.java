package io.featurehub.client.edge;

import io.featurehub.client.FeatureHubConfig;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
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

  // compared with a parameter's decoded name, exactly (featurehub_edge.request_url.steps)
  private static final Set<String> OWN_PARAMETERS =
    new HashSet<>(Arrays.asList("apiKey", "contextSha", "sdk_version", "xfeaturehub"));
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

    // featurehub_edge.query_parameters.api_key_encoding: one form, so a CDN keeps one copy
    url.append(config.apiKeys().stream().map(k -> "apiKey=" + queryEncode(k)).collect(Collectors.joining("&")));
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
   * path, less any parameter named like one of the SDK's (featurehub_edge.query_parameters.host_query). No
   * sdk_version: an update is not cached (featurehub_edge.feature_updates).
   */
  public static @NotNull String featureUpdateUrl(@NotNull FeatureHubConfig config, @NotNull String apiKey,
                                                 @NotNull String featureKey) {
    final StringBuilder url = new StringBuilder(config.baseUrl()).append("/features/").append(apiKey).append('/')
      .append(encodePathSegment(featureKey)).append('?');
    appendHostQuery(url, config.baseUrlQuery());

    // the host's query ends with '&', ready for the SDK's own parameters, of which an update has none
    url.setLength(url.length() - 1);

    return url.toString();
  }

  /**
   * A host's own query string comes first, without any parameter of the SDK's own name, so each is sent once
   * (featurehub_edge.query_parameters.host_query).
   */
  private static void appendHostQuery(@NotNull StringBuilder url, @Nullable String query) {
    if (query == null || query.isEmpty()) {
      return;
    }

    final String kept = Arrays.stream(hostQueryCharacters(query).split("&"))
      .filter(p -> !p.isEmpty())
      .filter(p -> !OWN_PARAMETERS.contains(parameterName(p)))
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

  /**
   * Of the headers the SDK is sending, its protocol headers (x-featurehub, If-None-Match and Last-Event-ID). The
   * clients set these over any the application's HTTP client adds by default, and remove any it adds that the SDK is
   * not sending (featurehub_edge.extra_headers.client_defaults).
   */
  public static @NotNull Map<String, String> protocolHeaders(@NotNull Map<String, String> headers) {
    final Map<String, String> own = new LinkedHashMap<>();

    headers.forEach((name, value) -> {
      if (name != null && value != null && isProtocolHeader(name)) {
        own.put(name, value);
      }
    });

    return Collections.unmodifiableMap(own);
  }

  public static boolean isProtocolHeader(@NotNull String name) {
    return PROTOCOL_HEADERS.contains(name.toLowerCase(Locale.ROOT));
  }

  /**
   * Encodes a feature key as a URL path segment: everything but the RFC 3986 unreserved characters as %XX.
   */
  static @NotNull String encodePathSegment(@NotNull String segment) {
    return encode(segment, "-_.~");
  }

  /**
   * Encodes as JavaScript's encodeURIComponent does: everything but letters, digits and - _ . ! ~ * ' ( ) as %XX, so
   * an API key's / is %2F and its * is left as it is.
   */
  public static @NotNull String encodeURIComponent(@NotNull String component) {
    return encode(component, "-_.!~*'()");
  }

  /**
   * featurehub_edge.request_url.query_encode: as encodeURIComponent, and every ' as %27, which is how fetch and the
   * WHATWG URL classes always send it.
   */
  public static @NotNull String queryEncode(@NotNull String component) {
    return encodeURIComponent(component).replace("'", "%27");
  }

  /**
   * featurehub_edge.request_url.invalid_characters: a query given by the application (the host's, or a snapshot URL's)
   * loses its tabs and line breaks, and only A-Z a-z 0-9 - . _ ~ ! $ ( ) * + , ; = : @ / ? &amp; and a % followed by two
   * hex digits are left as given. Every other character is encoded as %XX of its UTF-8 bytes, in uppercase hex, a %
   * that starts no escape as %25. Done here, not left to an HTTP library, as they differ in what they encode.
   */
  public static @NotNull String hostQueryCharacters(@NotNull String query) {
    final byte[] bytes = query.replace("\t", "").replace("\n", "").replace("\r", "").getBytes(StandardCharsets.UTF_8);
    final StringBuilder out = new StringBuilder();

    for (int i = 0; i < bytes.length; i++) {
      final int c = bytes[i] & 0xff;
      final boolean escape = c == '%' && i + 2 < bytes.length && isHex(bytes[i + 1]) && isHex(bytes[i + 2]);

      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
        "-._~!$()*+,;=:@/?&".indexOf(c) >= 0 || escape) {
        out.append((char) c);
      } else {
        out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
          .append(Character.toUpperCase(Character.forDigit(c & 0x0f, 16)));
      }
    }

    return out.toString();
  }

  private static boolean isHex(byte b) {
    return (b >= '0' && b <= '9') || (b >= 'a' && b <= 'f') || (b >= 'A' && b <= 'F');
  }

  /**
   * The name of a query parameter (the text before its first =, or all of it), decoded: %XX, and + as a space. A name
   * that can't be decoded is as written.
   */
  public static @NotNull String parameterName(@NotNull String parameter) {
    final int eq = parameter.indexOf('=');
    final String name = eq < 0 ? parameter : parameter.substring(0, eq);

    try {
      return URLDecoder.decode(name, "UTF-8");
    } catch (IllegalArgumentException | UnsupportedEncodingException e) {
      return name;
    }
  }

  private static @NotNull String encode(@NotNull String value, @NotNull String unreservedPunctuation) {
    final StringBuilder encoded = new StringBuilder();

    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      final int c = b & 0xff;

      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
        unreservedPunctuation.indexOf(c) >= 0) {
        encoded.append((char) c);
      } else {
        encoded.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
          .append(Character.toUpperCase(Character.forDigit(c & 0x0f, 16)));
      }
    }

    return encoded.toString();
  }
}
