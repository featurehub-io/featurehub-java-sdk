package todo.backend;

import io.featurehub.client.ClientContext;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.sdk.usageadapter.segment.SegmentAnalyticsSource;

import java.util.concurrent.Future;

public interface FeatureHub {
  FeatureHubConfig getConfig();
  SegmentAnalyticsSource segmentAnalytics();

  /** GET /features, or null when the todo server does not serve its features. */
  default @org.jetbrains.annotations.Nullable io.featurehub.client.snapshot.SnapshotHandler snapshotHandler() {
    return null;
  }
}
