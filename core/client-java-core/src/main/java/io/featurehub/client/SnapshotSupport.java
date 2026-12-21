package io.featurehub.client;

import io.featurehub.sse.model.FeatureState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * What the snapshot store (io.featurehub.client.snapshot) needs from a repository that its public API doesn't give:
 * the features as delivered, and a feature evaluated for a context without the value interceptors
 * (feature-snapshot-protocol.yaml server.evaluation.with_context). Not for application code.
 */
public final class SnapshotSupport {
  private SnapshotSupport() {
  }

  /** The features the repository holds, as delivered (keys code has only asked for are left out). */
  public static @NotNull List<FeatureState> heldFeatures(@NotNull InternalFeatureRepository repository) {
    final List<FeatureState> held = new ArrayList<>();

    for (io.featurehub.client.FeatureState<?> feature : repository.getAllFeatures()) {
      if (feature instanceof FeatureStateBase) {
        final FeatureState fs = ((FeatureStateBase<?>) feature).feature.fs;

        if (fs != null) {
          held.add(fs);
        }
      }
    }

    return held;
  }

  /**
   * The feature with this key evaluated for these attributes, without the value interceptors: its value and the id
   * of the strategy that gave it (null for the feature's own value), with the feature as the repository holds it.
   * Null if the repository doesn't have it. No usage is recorded.
   */
  public static @Nullable EvaluatedFeature evaluate(@NotNull InternalFeatureRepository repository,
                                                    @NotNull String key,
                                                    @NotNull Map<String, List<String>> attributes) {
    if (!repository.getFeatureKeys().contains(key)) {
      return null; // asking for it would make a placeholder for it
    }

    final FeatureStateBase<?> feature = repository.getFeat(key);
    final FeatureState fs = feature.feature.fs;

    if (fs == null) {
      return null;
    }

    if (fs.getStrategies() != null && !fs.getStrategies().isEmpty()) {
      final BaseClientContext context = new BaseClientContext(repository, null);
      context.attrs(attributes);

      final Applied applied = repository.applyFeature(fs.getStrategies(), key, fs.getId().toString(), context);

      if (applied.isMatched()) {
        return EvaluatedFeature.from(fs, applied.getValue(), applied.getStrategyId());
      }
    }

    return EvaluatedFeature.from(fs, fs.getValue(), null);
  }
}
