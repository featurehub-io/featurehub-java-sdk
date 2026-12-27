package io.featurehub.client.jersey;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.client.EdgeService;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.Readiness;
import io.featurehub.client.edge.EdgePolling;
import io.featurehub.client.edge.EdgeRetryService;
import io.featurehub.client.utils.SdkVersion;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import org.glassfish.jersey.client.ClientProperties;
import org.glassfish.jersey.client.filter.EncodingFeature;
import org.glassfish.jersey.message.DeflateEncoder;
import org.glassfish.jersey.message.GZipEncoder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Polls FeatureHub Edge with Jersey. What each request carries and what each answer means is decided by
 * {@link EdgePolling}; this makes the requests.
 */
public class RestClient implements EdgeService {
  private static final Logger log = LoggerFactory.getLogger(RestClient.class);
  static final String SDK = "Java-Jersey3";
  @NotNull private final InternalFeatureRepository repository;
  @NotNull private final FeatureService client;
  /** We made the client, so we close it. */
  private final boolean ownClient;
  @NotNull private final EdgeRetryService edgeRetryer;
  @NotNull private final FeatureHubConfig config;
  @NotNull private final EdgePolling polling;

  /**
   * a Rest client.
   *
   * @param repository - expected to be null, but able to be passed in because of special use cases
   * @param client - expected to be null, but able to be passed in because of testing
   * @param config - FH config
   * @param edgeRetryer - used for timeouts
   * @param stateTimeoutInSeconds - the poll interval if the config has not chosen one; 0 polls once
   */
  public RestClient(@Nullable InternalFeatureRepository repository,
                    @Nullable FeatureService client,
                    @NotNull FeatureHubConfig config,
                    @NotNull EdgeRetryService edgeRetryer,
                    int stateTimeoutInSeconds) {
    this.edgeRetryer = edgeRetryer;
    if (repository == null) {
      repository = (InternalFeatureRepository) config.getRepository();
    }

    this.repository = repository;
    this.config = config;
    this.ownClient = client == null;
    this.client = client == null ? makeClient(config) : client;
    this.polling = new EdgePolling(repository, config, EdgePolling.configuredInterval(config, stateTimeoutInSeconds),
      SdkVersion.sdkVersionHeader(SDK));
  }

  /**
   * Makes what sends the requests. It is closed when this is, so don't return one that is used elsewhere.
   */
  @NotNull protected FeatureService makeClient(FeatureHubConfig config) {
    Client client = ClientBuilder.newBuilder()
      .property(ClientProperties.CONNECT_TIMEOUT, edgeRetryer.getServerConnectTimeoutMs())
      .property(ClientProperties.READ_TIMEOUT, edgeRetryer.getServerReadTimeoutMs())
      // ask for compressed responses and transparently decompress them
      .register(new EncodingFeature(GZipEncoder.class, DeflateEncoder.class))
      .build();

    return new FeatureServiceImpl(client);
  }

  public Future<Readiness> poll() {
    final EdgePolling.Request request = polling.request();

    if (request == null) {
      log.trace("[featurehub-sdk] not polling, polling has stopped");
      return CompletableFuture.completedFuture(repository.getReadiness());
    }

    try {
      final FeatureService.EdgeResponse response = client.get(request.url, request.headers);
      polling.response(request, response.status, response.etag, response.body);
    } catch (Exception e) {
      polling.failure(request, e);
    }

    return CompletableFuture.completedFuture(repository.getReadiness());
  }

  /**
   * Stopped if FeatureHub has told us to stop (a 4xx or a 236) or we have been closed. Polling stops once we are.
   */
  public boolean isStopped() { return polling.isStopped(); }

  @Override
  public boolean needsContextChange(String newHeader, String contextSha) {
    return polling.needsContextChange(newHeader, contextSha);
  }

  @Override
  public void contextChanging(@Nullable String newHeader, @NotNull String contextSha) {
    polling.contextChange(newHeader, contextSha);
  }

  @Override
  public @NotNull Future<Readiness> contextChange(@Nullable String newHeader, @NotNull String contextSha) {
    polling.contextChange(newHeader, contextSha);
    return poll();
  }

  @Override
  public boolean isClientEvaluation() {
    return !config.isServerEvaluation();
  }

  @Override
  public void close() {
    polling.close();
    edgeRetryer.close();

    if (ownClient) {
      try {
        client.close();
      } catch (Exception e) {
        log.trace("[featurehub-sdk] failed to close client: {}", SafeLog.error(e));
      }
    }

    log.info("featurehub client closed.");
  }

  @Override
  public @NotNull FeatureHubConfig getConfig() {
    return config;
  }

  @Override
  public long currentInterval() {
    return polling.currentIntervalMs() / 1000;
  }

  @Override
  public long currentIntervalMs() {
    return polling.currentIntervalMs();
  }

  // for tests
  @NotNull EdgePolling getPolling() {
    return polling;
  }
}
