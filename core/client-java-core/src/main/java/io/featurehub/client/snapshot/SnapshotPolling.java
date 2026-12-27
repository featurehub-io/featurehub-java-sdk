package io.featurehub.client.snapshot;

import io.featurehub.client.FeatureStateUtils;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.edge.EdgeRequest;
import io.featurehub.client.utils.SafeLog;
import io.featurehub.sse.model.SSEResultState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The rules of the snapshot client (feature-snapshot-protocol.yaml client), which fetches features from your own
 * server rather than FeatureHub: what each request carries and what each answer means. An HTTP client makes the
 * requests. It computes no SHA: the server's ETag (or, without one, the snapshot's sha) is its validator.
 */
public class SnapshotPolling {
  private static final Logger log = LoggerFactory.getLogger(SnapshotPolling.class);
  /** Features from your own server are applied as any connection's are. */
  public static final String SOURCE = "featurehub-edge";

  private final InternalFeatureRepository repository;
  private final String baseUrl;
  private final boolean sendContext;
  private final Supplier<Map<String, String>> customHeaders;
  private final long intervalMs;
  private final Object lock = new Object();

  private String url;
  private long generation;
  // the repository's count of context changes for header. Guarded by lock
  private long repositoryContext;
  @Nullable private String header;
  @Nullable private String etag;
  @Nullable private String etagUrl;
  // the attributes of the context we are about to be given, and the header they make
  private Map<String, List<String>> nextAttributes = Collections.emptyMap();
  @Nullable private String nextHeader;
  // the current context has been asked for, whether or not it was answered
  private boolean requested;
  private boolean stopped;

  /** A request to make. */
  public static final class Request {
    @NotNull public final String url;
    @NotNull public final Map<String, String> headers;
    final long generation;
    // the change of context the request is for, as the repository counts them (transport.context_of_features)
    final long context;

    Request(@NotNull String url, @NotNull Map<String, String> headers, long generation, long context) {
      this.url = url;
      this.headers = headers;
      this.generation = generation;
      this.context = context;
    }
  }

  /**
   * @param url         your server's features URL, which may already have query parameters
   * @param sendContext send the context as query parameters (a server-evaluated style, single context client)
   * @param headers     sent with every request (gateway keys, auth, tracing), read for each one so they can change
   * @param interval    the poll interval; 0 polls once
   */
  public SnapshotPolling(@NotNull InternalFeatureRepository repository, @NotNull String url, boolean sendContext,
                         @NotNull Supplier<Map<String, String>> headers, @NotNull Duration interval) {
    this.repository = repository;
    this.baseUrl = url;
    this.url = url;
    this.sendContext = sendContext;
    this.customHeaders = headers;
    this.intervalMs = interval.toMillis();
  }

  /** @return the request to make now, or null if the server has rejected us for good */
  public @Nullable Request request() {
    synchronized (lock) {
      if (stopped) {
        return null;
      }

      final Map<String, String> headers = new LinkedHashMap<>();
      headers.put("Accept", "application/json");

      customHeaders.get().forEach((name, value) -> {
        // client.request.headers.precedence: the application's own If-None-Match is never sent, ETag or not: a 304 to a
        // first request would leave the client with no features
        if (!name.equalsIgnoreCase("If-None-Match") && !name.equalsIgnoreCase("Accept")) {
          headers.put(name, value);
        }
      });

      // only for exactly this URL: a context change means another URL, and another validator
      if (etag != null && url.equals(etagUrl)) {
        headers.put("If-None-Match", etag);
      }

      requested = true;
      return new Request(url, Collections.unmodifiableMap(headers), generation, repositoryContext);
    }
  }

  /**
   * The attributes of the context about to be given to {@link #contextChange}: its header can't tell a value holding
   * a "," from two values, and these can.
   */
  public void contextAttributes(@NotNull Map<String, List<String>> attributes) {
    final Map<String, List<String>> next = new LinkedHashMap<>();
    attributes.forEach((name, values) -> {
      if (values != null) {
        next.put(name, values.stream().filter(Objects::nonNull).collect(Collectors.toList()));
      }
    });

    synchronized (lock) {
      nextAttributes = next;
      nextHeader = FeatureStateUtils.generateXFeatureHubHeaderFromMap(next);
    }
  }

  // in the header's order, so the same context always has the same URL
  private Map<String, List<String>> attributesOf(@Nullable String header) {
    final Map<String, List<String>> attributes = attributes(header);

    if (header != null && header.equals(nextHeader)) {
      attributes.replaceAll((name, values) -> nextAttributes.getOrDefault(name, values));
    }

    return attributes;
  }

  /**
   * The context changed: with sendContext, later requests carry it as query parameters.
   *
   * @param header the context's x-featurehub header (null for none)
   * @return true if the URL changed
   */
  public boolean contextChange(@Nullable String header) {
    // the repository then ignores what a request for the old context brings (transport.context_of_features)
    final long context = repository.currentContext(header);

    synchronized (lock) {
      repositoryContext = context;
      this.header = header;
      final String next = sendContext ? url(baseUrl, attributesOf(header)) : baseUrl;

      if (next.equals(url)) {
        return false;
      }

      url = next;
      generation++;
      // coming back to the old context later has to fetch its features again, a 304 would leave the repository Stale
      etag = null;
      etagUrl = null;
      requested = false;
      return true;
    }
  }

  /** Asked for once: if that failed, or was answered without an ETag, the next poll asks again. */
  public boolean needsContextChange(@Nullable String header) {
    synchronized (lock) {
      return !requested || (sendContext && !(header == null ? this.header == null : header.equals(this.header)));
    }
  }

  /**
   * The server answered (client.responses).
   *
   * @throws SnapshotFormatException a 200 whose body is not a snapshot (retried at the next poll)
   */
  public void response(@NotNull Request request, int status, @Nullable String etagHeader, @Nullable String body) {
    if (status == 200) {
      final FeatureSnapshot snapshot = FeatureSnapshot.decode(repository.getJsonObjectMapper(), body);

      synchronized (lock) {
        if (request.generation != generation) {
          log.trace("[featurehub-sdk] ignoring a snapshot for a context that has since changed");
          return;
        }

        // applied holding the lock, so a context can't start changing between the check and the features reaching the
        // repository (which would make it Ready with the old context's), and only if the repository's context is still
        // the request's: it changes before we are told
        if (!repository.applyForContext(request.context, () -> {
          etag = etagHeader != null ? etagHeader : (snapshot.getSha() != null ? SnapshotSha.etag(snapshot.getSha()) : null);
          etagUrl = etag == null ? null : request.url;
          repository.updateFeatures(snapshot.getFeatures(), SOURCE);
        })) {
          log.trace("[featurehub-sdk] ignoring a snapshot for a context that has since changed");
        }
      }
    } else if (status == 304) {
      log.trace("[featurehub-sdk] no change");
    } else if (status >= 400 && status < 500 && status != 429) {
      synchronized (lock) {
        // a rejection of a context that has since been replaced says nothing about the new one, which is asked for next
        if (request.generation != generation || !repository.applyForContext(request.context, () -> {
          stopped = true;
          log.error("[featurehub-sdk] the features server rejected the request ({}), polling has stopped", status);
          repository.notify(SSEResultState.FAILURE, SOURCE);
        })) {
          log.warn("[featurehub-sdk] the features server rejected the request ({}) for a context that has since changed",
            status);
        }
      }
    } else {
      // 5xx and 429 (your server, or a gateway in front of it, may rate-limit): retried
      log.warn("[featurehub-sdk] the features server answered {}, polling again at the next interval", status);
    }
  }

  public void failure(@NotNull Request request, @NotNull Throwable e) {
    // an HTTP client's error often has the URL, so only its kind is logged (featurehub_edge.request_url.in_logs)
    log.warn("[featurehub-sdk] unable to fetch features from {}: {}", SafeLog.url(baseUrl), SafeLog.error(e));
  }

  public long currentIntervalMs() {
    return intervalMs;
  }

  public boolean isStopped() {
    synchronized (lock) {
      return stopped;
    }
  }

  public void close() {
    synchronized (lock) {
      stopped = true;
    }
  }

  // for tests
  @Nullable String getEtag() {
    synchronized (lock) {
      return etag;
    }
  }

  /**
   * The attributes of an x-featurehub header ("key=v1%2Cv2,..."): each key and its values decoded, the values split
   * on ",". A value that itself holds a "," can't be told apart from two values in the header, and is split unless
   * {@link #contextAttributes} gave the values.
   */
  static @NotNull Map<String, List<String>> attributes(@Nullable String header) {
    final Map<String, List<String>> attributes = new LinkedHashMap<>();

    if (header == null || header.isEmpty()) {
      return attributes;
    }

    for (String pair : header.split(",")) {
      final int eq = pair.indexOf('=');

      if (eq > 0) {
        attributes.put(decode(pair.substring(0, eq)), new ArrayList<>(Arrays.asList(decode(pair.substring(eq + 1)).split(",", -1))));
      }
    }

    return attributes;
  }

  /**
   * client.request.url_construction: the URL's own query parameters, byte for byte, less empty parts and any named like
   * one of the context's attributes; then the attributes that have a value, sorted by their encoded names, each value
   * a parameter (a list repeats the name), encoded as encodeURIComponent does with ' as %27. A fragment is never sent. No attributes
   * with a value: the URL as it is, less a fragment and with its query's characters treated as a host's.
   */
  static @NotNull String url(@NotNull String url, @NotNull Map<String, List<String>> attributes) {
    final TreeMap<String, List<String>> context = new TreeMap<>();

    attributes.forEach((name, values) -> {
      final List<String> present = values == null ? Collections.emptyList() :
        values.stream().filter(Objects::nonNull).collect(Collectors.toList());

      if (!present.isEmpty()) {
        // ordinal order of the encoded names: the encoded form is ASCII, so String's order is byte order
        context.put(EdgeRequest.queryEncode(name), present);
      }
    });

    final int fragment = url.indexOf('#');
    final String withoutFragment = fragment < 0 ? url : url.substring(0, fragment);
    final int q = withoutFragment.indexOf('?');

    if (context.isEmpty()) {
      // as it is, empty parts included, less a fragment and with its query's characters treated as a host's
      return q < 0 ? withoutFragment :
        withoutFragment.substring(0, q + 1) + EdgeRequest.hostQueryCharacters(withoutFragment.substring(q + 1));
    }
    final String base = q < 0 ? withoutFragment : withoutFragment.substring(0, q);
    final List<String> params = new ArrayList<>();

    if (q >= 0) {
      for (String part : EdgeRequest.hostQueryCharacters(withoutFragment.substring(q + 1)).split("&")) {
        if (!part.isEmpty() && !attributes.containsKey(EdgeRequest.parameterName(part))) {
          params.add(part);
        }
      }
    }

    context.forEach((name, values) -> {
      for (String value : values) {
        params.add(name + "=" + EdgeRequest.queryEncode(value));
      }
    });

    return base + "?" + String.join("&", params);
  }

  private static String decode(String s) {
    try {
      return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
    } catch (UnsupportedEncodingException e) {
      throw new IllegalStateException(e);
    }
  }
}
