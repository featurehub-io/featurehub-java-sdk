package todo.backend;

import cd.connect.lifecycle.ApplicationLifecycleManager;
import cd.connect.lifecycle.LifecycleStatus;
import com.segment.analytics.messages.Message;
import io.featurehub.client.EdgeFeatureHubConfig;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.interceptor.SystemPropertyValueInterceptor;
import io.featurehub.client.snapshot.SnapshotHandler;
import io.featurehub.client.jersey.JerseyFeatureHubClientFactory;
import io.featurehub.okhttp.OkHttpFeatureHubFactory;
import io.featurehub.sdk.redis.RedisSessionStore;
import io.featurehub.sdk.redis.RedisSessionStoreOptions;
import io.featurehub.sdk.usageadapter.opentelemetry.OpenTelemetryFeatureInterceptor;
import io.featurehub.sdk.usageadapter.opentelemetry.OpenTelemetryUsagePlugin;
import io.featurehub.sdk.usageadapter.segment.SegmentAnalyticsSource;
import io.featurehub.sdk.usageadapter.segment.SegmentMessageTransformer;
import io.featurehub.sdk.usageadapter.segment.SegmentUsagePlugin;
import io.featurehub.sdk.yaml.LocalYamlFeatureStore;
import io.featurehub.sdk.yaml.LocalYamlValueInterceptor;
import java.util.List;
import org.jetbrains.annotations.Nullable;
import redis.clients.jedis.JedisPool;

public class FeatureHubSource implements FeatureHub {
  String segmentWriteKey = FeatureHubConfig.getConfig("segment.write-key");
  Boolean openTelemetryEnabled = Boolean.parseBoolean(FeatureHubConfig.getConfig("feature-service.opentelemetry.enabled", "false"));
  // featurehub.client (or FEATUREHUB_CLIENT): jersey or okhttp
  Boolean useOkHttp = FeatureHubConfig.getConfig("featurehub.client", "jersey").equalsIgnoreCase("okhttp");

  @Nullable SegmentAnalyticsSource segmentAnalyticsSource;
  @Nullable SnapshotHandler snapshotHandler;

  private final FeatureHubConfig config;

  public FeatureHubSource() {
    if (System.getenv("FEATUREHUB_LOCAL_YAML") != null) {
      config = new EdgeFeatureHubConfig();
      new LocalYamlValueInterceptor(config, null, true);
      // registers itself
      new LocalYamlFeatureStore(config);
    } else {
      // FEATUREHUB_EDGE_URL, FEATUREHUB_CLIENT_API_KEY, FEATUREHUB_CONNECT_TYPE... or the older system properties
      config = FeatureHubSetup.config();

      if (useOkHttp) {
        config.setEdgeSupplierFactory(new OkHttpFeatureHubFactory());
      } else {
        config.setEdgeSupplierFactory(new JerseyFeatureHubClientFactory());
      }

      new SystemPropertyValueInterceptor(config);

      if (System.getenv("REDIS_URL") != null) {
        new RedisSessionStore(new JedisPool(System.getenv("REDIS_URL")), config, RedisSessionStoreOptions.builder().refreshTimeoutSeconds(5).build());
      }
    }

    if (segmentWriteKey != null) {
      final SegmentUsagePlugin segmentUsagePlugin = new SegmentUsagePlugin(segmentWriteKey,
        List.of(new SegmentMessageTransformer(Message.Type.values(),
          FeatureHubClientContextThreadLocal::get, false, true)));
      config.registerUsagePlugin(segmentUsagePlugin);
      segmentAnalyticsSource = segmentUsagePlugin;
    }

    if (openTelemetryEnabled) {
      // this won't do anything if otel isn't found or configured
      config.registerUsagePlugin(new OpenTelemetryUsagePlugin());
      // forces flags not to be overwritten and honours the ones in the baggage
      config.registerValueInterceptor(new OpenTelemetryFeatureInterceptor());
    }

    // GET /features: created before the connection starts, so it sees FeatureHub's first features
    snapshotHandler = FeatureHubSetup.snapshots(config);

    config.init();

    ApplicationLifecycleManager.registerListener(trans -> {
      if (trans.next == LifecycleStatus.TERMINATING) {
        close();
      }
    });
  }

  // used if you only want to listen to Redis for updates for example
  public void disconnectEdge() {
    // force edge to close so we stop listening for updates from FeatureHub and only get them from a local source
    // e.g. redis or whatever
    config.closeEdge();
  }


  @Override
  public FeatureHubConfig getConfig() {
    return config;
  }

  @Override
  public SegmentAnalyticsSource segmentAnalytics() {
    return segmentAnalyticsSource;
  }

  @Override
  public @Nullable SnapshotHandler snapshotHandler() {
    return snapshotHandler;
  }

  public void close() {
    config.close();
  }
}
