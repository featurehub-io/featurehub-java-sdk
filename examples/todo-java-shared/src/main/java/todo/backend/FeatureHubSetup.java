package todo.backend;

import io.featurehub.client.EdgeFeatureHubConfig;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureHubEnvironment;
import io.featurehub.client.snapshot.FeatureSnapshotStore;
import io.featurehub.client.snapshot.SnapshotHandler;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * How the todo servers connect to FeatureHub.
 *
 * <p>With FEATUREHUB_EDGE_URL and FEATUREHUB_CLIENT_API_KEY (or FEATUREHUB_SERVER_API_KEY) set, the SDK's own
 * environment variables decide everything: FEATUREHUB_CONNECT_TYPE and FEATUREHUB_CONNECT_INTERVAL choose how it
 * connects, and with neither it streams. Otherwise the older system properties are read (feature-service.host,
 * feature-service.api-key, feature-service.client and feature-service.poll-interval-seconds).
 */
public final class FeatureHubSetup {
  private static final Logger log = LoggerFactory.getLogger(FeatureHubSetup.class);

  private FeatureHubSetup() {
  }

  public static @NotNull EdgeFeatureHubConfig config() {
    if (FeatureHubEnvironment.get(FeatureHubEnvironment.EDGE_URL) != null) {
      return requireClientEvaluated(EdgeFeatureHubConfig.fromEnvironment());
    }

    final EdgeFeatureHubConfig config = requireClientEvaluated(new EdgeFeatureHubConfig(
      FeatureHubConfig.getRequiredConfig("feature-service.host"),
      FeatureHubConfig.getRequiredConfig("feature-service.api-key")));
    legacyMode(config);
    return config;
  }

  /**
   * The todo server handles requests for many users, so it needs a client-evaluated key: a server-evaluated key is for
   * one user, always (featurehub-protocol.yaml providers.context_change.single_context.one_user). It refuses to start
   * with one.
   */
  public static @NotNull EdgeFeatureHubConfig requireClientEvaluated(@NotNull EdgeFeatureHubConfig config) {
    if (config.isServerEvaluation()) {
      throw new IllegalStateException("the todo server handles many users, so it needs a client-evaluated API key "
        + "(one with a *): a server-evaluated key is for one user");
    }

    return config;
  }

  /**
   * The older ways of choosing how to connect, used only when FEATUREHUB_CONNECT_TYPE and FEATUREHUB_CONNECT_INTERVAL
   * are not set: FEATUREHUB_POLLING_INTERVAL (seconds; with FEATUREHUB_POLLING_PASSIVE set, passively), or
   * feature-service.client (sse, rest or rest-passive, rest-poll or rest-active) with
   * feature-service.poll-interval-seconds.
   */
  static void legacyMode(@NotNull FeatureHubConfig config) {
    if (FeatureHubEnvironment.get(FeatureHubEnvironment.CONNECT_TYPE) != null
        || FeatureHubEnvironment.get(FeatureHubEnvironment.CONNECT_INTERVAL) != null) {
      return;
    }

    final String legacyInterval = System.getenv("FEATUREHUB_POLLING_INTERVAL");

    if (legacyInterval != null) {
      final int seconds = Integer.parseInt(legacyInterval.trim());

      if (System.getenv("FEATUREHUB_POLLING_PASSIVE") != null) {
        config.restPassive(seconds);
      } else {
        config.restActive(seconds);
      }

      return;
    }

    final String client = FeatureHubConfig.getConfig("feature-service.client", "sse");
    final int pollInterval = Integer.parseInt(FeatureHubConfig.getConfig("feature-service.poll-interval-seconds", "5"));

    if (client.equals("rest") || client.equals("rest-passive")) {
      config.restPassive(pollInterval);
    } else if (client.equals("rest-poll") || client.equals("rest-active")) {
      config.restActive(pollInterval);
    } else {
      config.streaming();
    }
  }

  /**
   * Serves the features to the todo server's own clients (GET /features), if the key is client evaluated: a
   * server-evaluated key holds one context's values, which must not be served to anyone else. Create it before
   * {@code config.init()}, so it sees FeatureHub's first features.
   *
   * <p>A request with no context gets the features evaluated as for an empty context, unless
   * the snapshot.serve-strategies system property (or environment variable) is true, when it gets them with their strategies (for clients that evaluate
   * locally).
   */
  public static @Nullable SnapshotHandler snapshots(@NotNull FeatureHubConfig config) {
    if (config.isServerEvaluation() || config.getInternalRepository() == null) {
      log.info("GET /features is off: the API key is server evaluated");
      return null;
    }

    final boolean strategies = Boolean.parseBoolean(FeatureHubConfig.getConfig("snapshot.serve-strategies", "false"));

    return new SnapshotHandler(new FeatureSnapshotStore(config), config.getInternalRepository().getJsonObjectMapper())
      .serveStrategiesWithoutContext(strategies);
  }
}
