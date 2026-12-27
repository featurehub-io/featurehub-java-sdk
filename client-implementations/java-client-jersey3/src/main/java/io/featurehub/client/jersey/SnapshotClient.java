package io.featurehub.client.jersey;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.client.EdgeService;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureHubEnvironment;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.Readiness;
import io.featurehub.client.edge.EdgePolling;
import io.featurehub.client.snapshot.SnapshotPolling;
import jakarta.ws.rs.client.ClientBuilder;
import org.glassfish.jersey.client.ClientProperties;
import org.glassfish.jersey.client.filter.EncodingFeature;
import org.glassfish.jersey.message.DeflateEncoder;
import org.glassfish.jersey.message.GZipEncoder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

/**
 * Fetches features from your own server's snapshots (feature-snapshot-protocol.yaml client) with Jersey, for a
 * config made with {@code EdgeFeatureHubConfig.forFeaturesUrl}. What each request carries and what each answer means
 * is decided by {@link SnapshotPolling}; this makes the requests.
 */
public class SnapshotClient implements EdgeService {
  private static final Logger log = LoggerFactory.getLogger(SnapshotClient.class);
  /** How long connecting, and reading, may take unless FEATUREHUB_POLLING_REQ_TIMEOUT says otherwise. */
  public static final int DEFAULT_TIMEOUT_MS = 30_000;

  @NotNull private final InternalFeatureRepository repository;
  @NotNull private final FeatureHubConfig config;
  @NotNull private final FeatureService client;
  /** We made the client, so we close it. */
  private final boolean ownClient;
  @NotNull private final SnapshotPolling polling;

  public SnapshotClient(@Nullable InternalFeatureRepository repository, @NotNull FeatureHubConfig config) {
    this(repository, config, null);
  }

  /** With your own FeatureService (for tests, or a client configured with a proxy), which is yours to close. */
  public SnapshotClient(@Nullable InternalFeatureRepository repository, @NotNull FeatureHubConfig config,
                        @Nullable FeatureService client) {
    this.repository = repository != null ? repository : Objects.requireNonNull(config.getInternalRepository());
    this.config = config;
    this.ownClient = client == null;
    this.client = client != null ? client : makeClient();
    this.polling = new SnapshotPolling(this.repository,
      Objects.requireNonNull(config.getFeaturesUrl(), "the config has no features URL"),
      config.isServerEvaluation(), config::getExtraHeaders, EdgePolling.configuredInterval(config, 0));
  }

  private static FeatureService makeClient() {
    final int timeout = FeatureHubEnvironment.pollingRequestTimeoutMs(Duration.ofMillis(DEFAULT_TIMEOUT_MS));

    return new FeatureServiceImpl(ClientBuilder.newBuilder()
      .property(ClientProperties.CONNECT_TIMEOUT, timeout)
      .property(ClientProperties.READ_TIMEOUT, timeout)
      .register(new EncodingFeature(GZipEncoder.class, DeflateEncoder.class))
      .build());
  }

  @Override
  public Future<Readiness> poll() {
    final SnapshotPolling.Request request = polling.request();

    if (request != null) {
      try {
        final FeatureService.EdgeResponse response = client.get(request.url, request.headers);
        polling.response(request, response.status, response.etag, response.body);
      } catch (Exception e) {
        polling.failure(request, e);
      }
    }

    return CompletableFuture.completedFuture(repository.getReadiness());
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
      try {
        client.close();
      } catch (Exception e) {
        log.trace("[featurehub-sdk] failed to close client: {}", SafeLog.error(e));
      }
    }
  }

  @Override
  public @NotNull FeatureHubConfig getConfig() {
    return config;
  }
}
