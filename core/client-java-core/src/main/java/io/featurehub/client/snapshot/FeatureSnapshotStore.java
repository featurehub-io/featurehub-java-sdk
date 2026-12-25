package io.featurehub.client.snapshot;

import io.featurehub.client.ClientFeatureRepository;
import io.featurehub.client.EvaluatedFeature;
import io.featurehub.client.EvaluationContextMapper;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.FeatureStateUtils;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.InvalidContextException;
import io.featurehub.client.RawUpdateFeatureListener;
import io.featurehub.client.SnapshotSupport;
import io.featurehub.client.utils.FeatureStateJson;
import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.sse.model.FeatureState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Serves the repository's features to your own server's clients as snapshots (feature-snapshot-protocol.yaml
 * server.snapshot_store). It supplies no features: it follows the repository's raw feature updates, from FeatureHub
 * and from every other store, and keeps its own copy of the features as delivered, strategies included, and their
 * SHA. {@link #featureSnapshot} turns a request's context into a snapshot and its ETag.
 *
 * <p>Create it after any other store (say Redis) and before the config starts its connection
 * ({@code config.init()}): it starts with the features the repository already holds, and sees FeatureHub's first
 * full set.
 *
 * <p>The server must connect to FeatureHub with a client-evaluated API key (one with a {@code *}), so the
 * repository holds every feature's strategies and can evaluate them for each request's context. With a
 * server-evaluated key the store refuses to attach: it logs an error and is never ready, so every request gets 503
 * rather than the server's own context's values.
 *
 * <p>Value interceptors are never applied: local overrides stay local.
 */
public class FeatureSnapshotStore implements RawUpdateFeatureListener {
  private static final Logger log = LoggerFactory.getLogger(FeatureSnapshotStore.class);
  public static final String SOURCE = "snapshot-store";

  @Nullable private final InternalFeatureRepository repository;
  @Nullable private final JavascriptObjectMapper mapper;
  private final boolean connected;
  private final Object lock = new Object();
  // the features by id, as delivered
  private Map<UUID, FeatureState> copy = new LinkedHashMap<>();
  private String featuresInput = "";
  private boolean ready;

  /** A snapshot and its ETag, which the server sends with it. */
  public static class Snapshot {
    @NotNull private final FeatureSnapshot snapshot;
    @NotNull private final String etag;

    Snapshot(@NotNull FeatureSnapshot snapshot, @NotNull String etag) {
      this.snapshot = snapshot;
      this.etag = etag;
    }

    public @NotNull FeatureSnapshot getSnapshot() {
      return snapshot;
    }

    /** encoding.etag: the snapshot's sha in double quotes. */
    public @NotNull String getEtag() {
      return etag;
    }
  }

  public FeatureSnapshotStore(@NotNull FeatureHubConfig config) {
    this.repository = config.getInternalRepository();

    if (repository == null) {
      throw new IllegalStateException("the config is closed: there is no repository to follow");
    }

    this.mapper = repository.getJsonObjectMapper();

    if (config.isServerEvaluation()) {
      log.error("[featurehub-sdk] the snapshot store can't be used with a server-evaluated API key: FeatureHub "
        + "evaluates its features for the server's one context, so every client would get that context's values. "
        + "Use a client-evaluated key (one with a '*'). Every snapshot request will be answered 503.");
      this.connected = false;
      return;
    }

    synchronized (lock) {
      final List<FeatureState> held = SnapshotSupport.heldFeatures(repository);
      replace(held);
      // a store attached before this one (Redis, say) may have loaded features: a seed with features makes it ready
      ready = !held.isEmpty();
    }

    repository.registerRawUpdateFeatureListener(this);
    this.connected = true;
  }

  /** Whether it attached: it does not for a server-evaluated key. */
  public boolean isConnected() {
    return connected;
  }

  /** After its first full set (or a seed with features); before then every snapshot is a not-ready error. */
  public boolean isReady() {
    synchronized (lock) {
      return ready;
    }
  }

  // --- following the repository ---

  @Override
  public void updateFeatures(@NotNull List<FeatureState> features, @NotNull String source) {
    if (SOURCE.equals(source)) return;

    synchronized (lock) {
      // copy.out_of_date_store: what another store sent may be a copy from before a rename the repository kept, so
      // the copy is the repository's features, which are applied by then
      replace(ClientFeatureRepository.STORE_SOURCES.contains(source) ? SnapshotSupport.heldFeatures(repository) : features);
      ready = true;
    }
  }

  @Override
  public void updateFeature(@NotNull FeatureState feature, @NotNull String source) {
    if (SOURCE.equals(source) || feature.getId() == null) return;

    synchronized (lock) {
      if (ClientFeatureRepository.STORE_SOURCES.contains(source)) {
        // copy.out_of_date_store, as for a full set
        replace(SnapshotSupport.heldFeatures(repository));
        return;
      }

      final FeatureState held = copy.get(feature.getId());

      // featurehub-protocol.yaml repository.update_rule: the copy is by id, so a renamed feature replaces itself
      if (held != null) {
        final long heldVersion = held.getVersion() == null ? -1 : held.getVersion();
        final long version = feature.getVersion() == null ? -1 : feature.getVersion();

        if (heldVersion > version || (heldVersion == version && Objects.equals(held.getValue(), feature.getValue())
            && Objects.equals(held.getV(), feature.getV()) && Objects.equals(held.getL(), feature.getL())
            && Objects.equals(held.getKey(), feature.getKey()) && held.getType() == feature.getType()
            && FeatureStateUtils.sameStrategies(held.getStrategies(), feature.getStrategies()))) {
          return;
        }
      }

      copy.put(feature.getId(), deepCopy(Collections.singletonList(feature)).get(0));
      featuresInput = SnapshotSha.featuresInput(copy.values());
    }
  }

  @Override
  public void deleteFeature(@NotNull FeatureState feature, @NotNull String source) {
    if (SOURCE.equals(source)) return;

    synchronized (lock) {
      if (feature.getId() != null) {
        copy.remove(feature.getId());
      } else if (feature.getKey() != null) {
        copy.values().removeIf(f -> feature.getKey().equals(f.getKey()));
      }

      featuresInput = SnapshotSha.featuresInput(copy.values());
    }
  }

  @Override
  public void close() {
    synchronized (lock) {
      copy = new LinkedHashMap<>();
      featuresInput = "";
      ready = false;
    }
  }

  // holding lock
  private void replace(@NotNull List<FeatureState> features) {
    final Map<UUID, FeatureState> next = new LinkedHashMap<>();

    for (FeatureState f : deepCopy(features)) {
      if (f.getId() != null) {
        next.put(f.getId(), f);
      }
    }

    copy = next;
    featuresInput = SnapshotSha.featuresInput(copy.values());
  }

  private @NotNull List<FeatureState> deepCopy(@NotNull List<FeatureState> features) {
    try {
      return FeatureStateJson.copy(Objects.requireNonNull(mapper), features);
    } catch (Exception e) {
      throw new IllegalStateException("unable to copy the features", e);
    }
  }

  // --- snapshots ---

  /** {@link #featureSnapshot(Map, boolean)}, evaluating as for an empty context when there is none. */
  public @NotNull Snapshot featureSnapshot(@Nullable Map<String, ?> context) {
    return featureSnapshot(context, false);
  }

  /**
   * The snapshot for a request's context (snapshot_api).
   *
   * <ul>
   *   <li>With a context, the features are evaluated for it, whatever {@code includeStrategies} says: values only,
   *   no strategies.</li>
   *   <li>With no context (null or empty), and {@code includeStrategies} false (the default), they are evaluated as
   *   for an empty context. A client that evaluates locally (and so sends no context) then gets every feature's
   *   default value, whatever its own context: a server for such clients must pass true.</li>
   *   <li>With no context and {@code includeStrategies} true, they are served as delivered, strategies included.
   *   That exposes every strategy and its values: only serve it to trusted clients.</li>
   * </ul>
   *
   * @throws InvalidContextException   the context can't be used (answer 400)
   * @throws SnapshotNotReadyException there are no features yet (answer 503)
   */
  public @NotNull Snapshot featureSnapshot(@Nullable Map<String, ?> context, boolean includeStrategies) {
    final Map<String, List<String>> attributes = EvaluationContextMapper.map(context);
    final String header = FeatureStateUtils.generateXFeatureHubHeaderFromMap(attributes);
    final boolean asDelivered = includeStrategies && header == null;

    final List<FeatureState> features;
    final String input;

    synchronized (lock) {
      checkReady();
      features = new ArrayList<>(copy.values());
      input = featuresInput;
    }

    final String sha = SnapshotSha.sha(input, !asDelivered, asDelivered ? null : header);

    if (asDelivered) {
      return new Snapshot(new FeatureSnapshot(sha, deepCopy(features)), SnapshotSha.etag(sha));
    }

    final List<FeatureState> evaluated = new ArrayList<>(features.size());

    for (FeatureState feature : features) {
      final EvaluatedFeature result = SnapshotSupport.evaluate(Objects.requireNonNull(repository), feature.getKey(), attributes);

      if (result == null || result.getFeatureState() == null) {
        continue; // deleted meanwhile
      }

      final FeatureState held = result.getFeatureState();

      evaluated.add(new FeatureState()
        .id(held.getId())
        .key(held.getKey())
        .l(held.getL())
        .version(held.getVersion())
        .type(held.getType())
        .featureProperties(held.getFeatureProperties() == null ? null : new LinkedHashMap<>(held.getFeatureProperties()))
        .environmentId(held.getEnvironmentId())
        .value(result.getValue())
        .v(result.getStrategyId())
        .strategies(null));
    }

    return new Snapshot(new FeatureSnapshot(sha, evaluated), SnapshotSha.etag(sha));
  }

  /**
   * The ETag {@link #featureSnapshot(Map, boolean)} would give, without evaluating anything: for the If-None-Match
   * check, which can then come first.
   */
  public @NotNull String etag(@Nullable Map<String, ?> context, boolean includeStrategies) {
    final String header = FeatureStateUtils.generateXFeatureHubHeaderFromMap(EvaluationContextMapper.map(context));
    final boolean asDelivered = includeStrategies && header == null;

    final String input;

    synchronized (lock) {
      checkReady();
      input = featuresInput;
    }

    return SnapshotSha.etag(SnapshotSha.sha(input, !asDelivered, asDelivered ? null : header));
  }

  // holding lock
  private void checkReady() {
    if (!connected) {
      throw new SnapshotNotReadyException("the snapshot store did not attach: the API key is server-evaluated");
    }

    if (!ready) {
      throw new SnapshotNotReadyException("there are no features yet");
    }
  }
}
