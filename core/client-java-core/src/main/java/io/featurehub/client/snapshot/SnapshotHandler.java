package io.featurehub.client.snapshot;

import io.featurehub.client.InvalidContextException;
import io.featurehub.javascript.JavascriptObjectMapper;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Answers {@code GET /features} for a snapshot server (feature-snapshot-protocol.yaml server.endpoint) from a
 * {@link FeatureSnapshotStore}, whatever HTTP framework the server uses: give it the request's raw query string and
 * If-None-Match header, and send back the status, headers and body it returns.
 *
 * <p>The query parameters are the evaluation context (a name given once is a string, a repeated name a list), and
 * the features are evaluated for it. A request without any is evaluated as for an empty context unless
 * {@link #serveStrategiesWithoutContext(boolean)} is on, when the features are served as delivered, strategies
 * included: clients that evaluate locally send no context, and need that, but it exposes every strategy and its
 * values, so only turn it on for trusted clients.
 */
public class SnapshotHandler {
  private static final Logger log = LoggerFactory.getLogger(SnapshotHandler.class);

  private final FeatureSnapshotStore store;
  private final JavascriptObjectMapper mapper;
  private boolean serveStrategiesWithoutContext;

  /** What to send back. */
  public static class Response {
    private final int status;
    private final Map<String, String> headers;
    @Nullable private final String body;

    Response(int status, Map<String, String> headers, @Nullable String body) {
      this.status = status;
      this.headers = Collections.unmodifiableMap(headers);
      this.body = body;
    }

    public int getStatus() {
      return status;
    }

    public @NotNull Map<String, String> getHeaders() {
      return headers;
    }

    /** The body, or null for none (304). */
    public @Nullable String getBody() {
      return body;
    }
  }

  public SnapshotHandler(@NotNull FeatureSnapshotStore store, @NotNull JavascriptObjectMapper mapper) {
    this.store = store;
    this.mapper = mapper;
  }

  /** Serve the features as delivered, strategies included, to a request with no context. Off by default. */
  public SnapshotHandler serveStrategiesWithoutContext(boolean serve) {
    this.serveStrategiesWithoutContext = serve;
    return this;
  }

  /**
   * The CORS headers browsers on another origin need (server.cors): add them to every response, and answer an
   * OPTIONS preflight with them and 204.
   */
  public static @NotNull Map<String, String> corsHeaders() {
    final Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Access-Control-Allow-Origin", "*");
    headers.put("Access-Control-Allow-Headers", "*");
    headers.put("Access-Control-Allow-Methods", "GET, OPTIONS");
    headers.put("Access-Control-Expose-Headers", "ETag");
    return headers;
  }

  public @NotNull Response handle(@Nullable String rawQuery, @Nullable String ifNoneMatch) {
    final Map<String, String> headers = corsHeaders();
    final Map<String, Object> context;

    try {
      context = parseQuery(rawQuery);
    } catch (IllegalArgumentException e) {
      headers.put("Content-Type", "text/plain");
      return new Response(400, headers, "the query string can't be read");
    }

    try {
      final String etag = store.etag(context, serveStrategiesWithoutContext);
      headers.put("Cache-Control", "no-cache");

      if (matches(ifNoneMatch, etag)) {
        headers.put("ETag", etag);
        return new Response(304, headers, null);
      }

      final FeatureSnapshotStore.Snapshot snapshot = store.featureSnapshot(context, serveStrategiesWithoutContext);
      headers.put("ETag", snapshot.getEtag());
      headers.put("Content-Type", "application/json");
      return new Response(200, headers, snapshot.getSnapshot().toJson(mapper));
    } catch (InvalidContextException e) {
      headers.remove("Cache-Control");
      headers.put("Content-Type", "text/plain");
      return new Response(400, headers, e.getMessage());
    } catch (SnapshotNotReadyException e) {
      headers.remove("Cache-Control");
      headers.put("Content-Type", "text/plain");
      return new Response(503, headers, e.getMessage());
    }
  }

  /**
   * The context in a query string: each distinct name is an attribute, a string if given once and a list of strings
   * if repeated. "+" and "%20" are both a space.
   */
  public static @NotNull Map<String, Object> parseQuery(@Nullable String rawQuery) {
    final Map<String, List<String>> values = new LinkedHashMap<>();

    if (rawQuery != null && !rawQuery.isEmpty()) {
      for (String part : rawQuery.split("&")) {
        if (part.isEmpty()) continue;

        final int eq = part.indexOf('=');
        final String name = decode(eq < 0 ? part : part.substring(0, eq));
        final String value = eq < 0 ? "" : decode(part.substring(eq + 1));

        if (!name.isEmpty()) {
          values.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
      }
    }

    final Map<String, Object> context = new LinkedHashMap<>();
    values.forEach((name, list) -> context.put(name, list.size() == 1 ? list.get(0) : list));
    return context;
  }

  private static String decode(String s) {
    try {
      return URLDecoder.decode(s, "UTF-8");
    } catch (UnsupportedEncodingException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * server.endpoint.conditional_requests: split on ",", trim, drop a leading W/; a match is "*" or the ETag exactly.
   */
  public static boolean matches(@Nullable String ifNoneMatch, @NotNull String etag) {
    if (ifNoneMatch == null) {
      return false;
    }

    for (String tag : ifNoneMatch.split(",")) {
      String t = tag.trim();

      if (t.startsWith("W/")) {
        t = t.substring(2);
      }

      if (t.equals("*") || t.equals(etag)) {
        return true;
      }
    }

    return false;
  }
}
