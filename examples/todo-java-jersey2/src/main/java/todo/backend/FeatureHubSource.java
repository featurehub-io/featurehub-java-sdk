package todo.backend;

import cd.connect.lifecycle.ApplicationLifecycleManager;
import cd.connect.lifecycle.LifecycleStatus;
import com.segment.analytics.messages.Message;
import io.featurehub.client.EdgeFeatureHubConfig;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.interceptor.SystemPropertyValueInterceptor;
import io.featurehub.client.snapshot.SnapshotHandler;
import io.featurehub.sdk.usageadapter.opentelemetry.OpenTelemetryUsagePlugin;
import io.featurehub.sdk.usageadapter.segment.SegmentAnalyticsSource;
import io.featurehub.sdk.usageadapter.segment.SegmentMessageTransformer;
import io.featurehub.sdk.usageadapter.segment.SegmentUsagePlugin;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public class FeatureHubSource implements FeatureHub {
  String segmentWriteKey = FeatureHubConfig.getConfig("segment.write-key");
  Boolean openTelemetryEnabled = Boolean.parseBoolean(FeatureHubConfig.getConfig("feature-service.opentelemetry.enabled", "false"));

  @Nullable SegmentAnalyticsSource segmentAnalyticsSource;
  @Nullable SnapshotHandler snapshotHandler;

  private final FeatureHubConfig config;

  public FeatureHubSource() {
    // FEATUREHUB_EDGE_URL, FEATUREHUB_CLIENT_API_KEY, FEATUREHUB_CONNECT_TYPE... or the older system properties
    config = FeatureHubSetup.config()
      .registerValueInterceptor(new SystemPropertyValueInterceptor());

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
