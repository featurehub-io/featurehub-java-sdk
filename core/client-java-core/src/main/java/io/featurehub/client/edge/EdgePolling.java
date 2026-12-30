package io.featurehub.client.edge;

import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureHubEnvironment;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.utils.FeatureStateJson;
import io.featurehub.client.utils.SafeLog;
import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.sse.model.FeatureEnvironmentCollection;
import io.featurehub.sse.model.FeatureState;
import io.featurehub.sse.model.SSEResultState;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Polling FeatureHub Edge (featurehub-protocol.yaml featurehub_edge.polling), whatever HTTP library makes the
 * request: each client asks this for the request to make ({@link #request()}), makes it, and hands back what came
 * of it ({@link #response} or {@link #failure}). This holds everything the protocol decides: the URL and headers,
 * the ETag for the current context, what each status means, the body's shape, the pollInterval FeatureHub asks for
 * and when to stop for good.
 */
public class EdgePolling {
  private static final Logger log = LoggerFactory.getLogger(EdgePolling.class);
  private static final String SOURCE = "polling";

  @NotNull private final InternalFeatureRepository repository;
  @NotNull private final FeatureHubConfig config;
  @NotNull private final JavascriptObjectMapper mapper;
  @NotNull private final String sdkHeader;
  private final long configuredIntervalMs;

  private final Object lock = new Object();
  @Nullable private String xFeaturehubHeader;
  @NotNull private String contextSha = "0";
  // which context the ETag and any request in flight belong to: a context change moves it on
  private long contextGeneration = 0;
  // the repository's count of context changes for xFeaturehubHeader. Guarded by lock
  private long repositoryContext;
  @Nullable private String etag;
  // the current context has been asked for, whether or not it was answered
  private boolean requested;
  // the interval in use: FeatureHub's pollInterval if it gave one, otherwise the configured interval
  private volatile long intervalMs;
  // once stopped (a 4xx, a 236, or closed) no more requests are made
  private volatile boolean stopped;
  // closed: nothing a request made before brings is used, as the config may have replaced us with another connection
  // for the same context (featurehub-protocol.yaml transport.replaced_connection). Set under the lock
  private boolean closed;

  /**
   * What to request: made by {@link #request()}, and handed back with its outcome.
   */
  public static final class Request {
    @NotNull public final String url;
    /**
     * every header to send: the application's extra headers, then the SDK's own
     */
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
   * @param configuredInterval - the poll interval; 0 polls once. Must be 0 or at least 5 seconds (outside test mode).
   * @param sdkHeader - the X-SDK header to send, naming the client library
   */
  public EdgePolling(@NotNull InternalFeatureRepository repository, @NotNull FeatureHubConfig config,
                     @NotNull Duration configuredInterval, @NotNull String sdkHeader) {
    this.repository = repository;
    this.config = config;
    this.mapper = repository.getJsonObjectMapper();
    this.sdkHeader = sdkHeader;
    this.configuredIntervalMs = configuredInterval.toMillis();
    this.intervalMs = configuredIntervalMs;
  }

  /**
   * The interval a client was configured with: the config's, if it has chosen one, otherwise the seconds the client
   * was constructed with.
   */
  public static @NotNull Duration configuredInterval(@NotNull FeatureHubConfig config, long fallbackSeconds) {
    final Duration interval = config.getPollInterval();
    return interval != null ? interval : Duration.ofSeconds(Math.max(0, fallbackSeconds));
  }

  /**
   * @return the request to make now, or null if polling has stopped for good
   */
  public @Nullable Request request() {
    synchronized (lock) {
      if (stopped) {
        return null;
      }

      final Map<String, String> headers = new LinkedHashMap<>(EdgeRequest.extraHeaders(config));

      if (xFeaturehubHeader != null) {
        headers.put("x-featurehub", xFeaturehubHeader);
      }

      if (etag != null) {
        headers.put("If-None-Match", etag);
      }

      headers.put("X-SDK", sdkHeader);
      requested = true;

      return new Request(EdgeRequest.pollingUrl(config, contextSha), Collections.unmodifiableMap(headers),
        contextGeneration, repositoryContext);
    }
  }

  /**
   * The context changed: later requests carry the new one, and the ETag (which belonged to the old one) is dropped.
   *
   * @return true if the context is not the one already being polled for
   */
  public boolean contextChange(@Nullable String header, @NotNull String sha) {
    // the repository then ignores what a request for the old context brings (transport.context_of_features)
    final long context = repository.currentContext(header);

    synchronized (lock) {
      repositoryContext = context;
      final boolean changed = !sha.equals(contextSha) || (header == null ? xFeaturehubHeader != null :
        !header.equals(xFeaturehubHeader));

      xFeaturehubHeader = header;
      contextSha = sha;

      if (changed) {
        contextGeneration++;
        etag = null;
        requested = false;
      }

      return changed;
    }
  }

  /**
   * Asked for once: if that failed, or was answered without an ETag, the next poll asks again, not each new context
   * (featurehub-protocol.yaml polling_transport.passive_polling.failure_backoff).
   *
   * @return true if the context has not been asked for yet, or has changed (server evaluated keys)
   */
  public boolean needsContextChange(@Nullable String header, @NotNull String sha) {
    synchronized (lock) {
      // a client evaluated key's context never goes to Edge, so only a server evaluated one can change what it holds
      return !requested || (config.isServerEvaluation() && !sha.equals(contextSha));
    }
  }

  /**
   * The request was answered.
   *
   * @param status - the HTTP status
   * @param etagHeader - the response's ETag header, if any
   * @param body - the response's body, if any
   */
  public void response(@NotNull Request request, int status, @Nullable String etagHeader, @Nullable String body) {
    log.trace("[featurehub-sdk] polling response {}", status);

    synchronized (lock) {
      if (closed) {
        log.trace("[featurehub-sdk] ignoring a polling response that came after the connection was closed");
        return;
      }
    }

    if (status == 200 || status == 236) {
      final List<FeatureEnvironmentCollection> environments = parse(body);

      if (environments == null) {
        // an error, as for a network error: nothing is notified and the next poll retries (polling.body)
        return;
      }

      final List<FeatureState> states = new ArrayList<>();
      Integer smallest = null;
      final int floor = FeatureHubEnvironment.minimumServerPollIntervalSeconds();

      for (FeatureEnvironmentCollection environment : environments) {
        if (environment == null) {
          continue;
        }

        if (environment.getFeatures() != null) {
          for (FeatureState feature : environment.getFeatures()) {
            if (feature != null) {
              feature.setEnvironmentId(environment.getId());
              states.add(feature);
            }
          }
        }

        final Integer pollInterval = environment.getPollInterval();
        if (pollInterval != null && pollInterval >= floor && (smallest == null || pollInterval < smallest)) {
          smallest = pollInterval;
        }
      }

      // a context changed while this was in flight: the answer is for the old context, so neither its features nor
      // its ETag are kept (polling.etag). They are applied holding the lock, so a context can't start changing between
      // the check and the features reaching the repository (which would make it Ready with the old context's).
      synchronized (lock) {
        if (closed || request.generation != contextGeneration) {
          log.trace("[featurehub-sdk] ignoring a polling response for a context that has since changed");
          return;
        }

        final Integer pollInterval = smallest;

        // and only if the repository's context is still the request's: it changes before we are told
        // (transport.context_of_features)
        if (!repository.applyForContext(request.context, () -> {
          etag = etagHeader;

          // with a configured interval of 0 (poll once) a pollInterval does not start polling again
          if (configuredIntervalMs > 0) {
            intervalMs = pollInterval == null ? configuredIntervalMs : pollInterval * 1000L;
          }

          repository.updateFeatures(states, SOURCE);

          if (status == 236) {
            stopForGood();
            repository.markEnvironmentStale();
          }
        })) {
          log.trace("[featurehub-sdk] ignoring a polling response for a context that has since changed");
        }
      }
    } else if (status == 304) {
      // nothing has changed: the ETag is kept and sent again (polling.etag)
      log.trace("[featurehub-sdk] no change");
    } else if (status >= 400 && status < 500) {
      // the key is rejected, 429 included: it will not change by asking again. A rejection of a context that has since
      // been replaced (its header, say) says nothing about the new one, which is asked for next
      synchronized (lock) {
        if (closed) {
          return;
        }

        if (request.generation != contextGeneration || !repository.applyForContext(request.context, () -> {
          log.error("[featurehub-sdk] FeatureHub rejected the request ({}), polling has stopped", status);
          stopForGood();
          repository.notify(SSEResultState.FAILURE, SOURCE);
        })) {
          log.warn("[featurehub-sdk] FeatureHub rejected the request ({}) for a context that has since changed", status);
        }
      }
    } else {
      log.warn("[featurehub-sdk] FeatureHub answered {}, polling again at the next interval", status);
    }
  }

  /**
   * The request failed (could not connect, timed out...): the next poll retries.
   */
  public void failure(@NotNull Request request, @NotNull Throwable e) {
    // an HTTP client's error often has the URL, so only its kind is logged (featurehub_edge.request_url.in_logs)
    log.warn("[featurehub-sdk] unable to poll FeatureHub at {}: {}", SafeLog.url(config.baseUrl()), SafeLog.error(e));
  }

  private void stopForGood() {
    stopped = true;
  }

  /**
   * @return the environments, or null (logged) if the body is not what FeatureHub sends: an array of environment
   * objects, each with an optional features array
   */
  @Nullable List<FeatureEnvironmentCollection> parse(@Nullable String body) {
    if (body == null || body.trim().isEmpty()) {
      log.error("[featurehub-sdk] FeatureHub sent no body, ignoring the response");
      return null;
    }

    try {
      final Object raw = mapper.readValue(body, Object.class);

      if (!(raw instanceof List)) {
        log.error("[featurehub-sdk] FeatureHub's response is not an array of environments, ignoring it");
        return null;
      }

      for (Object entry : (List<?>) raw) {
        if (entry == null) {
          continue;
        }

        if (!(entry instanceof Map)) {
          log.error("[featurehub-sdk] FeatureHub's response holds something that is not an environment, ignoring it");
          return null;
        }

        final Object features = ((Map<?, ?>) entry).get("features");

        if (features != null && !(features instanceof List)) {
          log.error("[featurehub-sdk] an environment's features is not an array, ignoring the response");
          return null;
        }
      }

      return FeatureStateJson.readFeatureCollection(mapper, body, (List<?>) raw);
    } catch (Exception e) {
      log.error("[featurehub-sdk] unable to read FeatureHub's response ({}), ignoring it", SafeLog.error(e));
      return null;
    }
  }

  /**
   * @return the interval in milliseconds: FeatureHub's pollInterval if it gave one, otherwise the configured
   * interval. 0 polls once.
   */
  public long currentIntervalMs() {
    return intervalMs;
  }

  public boolean isStopped() {
    return stopped;
  }

  /**
   * Stop polling for good.
   */
  public void close() {
    synchronized (lock) {
      closed = true;
      stopped = true;
    }
  }

  // for tests
  public void setEtag(@Nullable String etag) {
    synchronized (lock) {
      this.etag = etag;
    }
  }

  // for tests
  public @Nullable String getEtag() {
    synchronized (lock) {
      return etag;
    }
  }
}
