package io.featurehub.client.snapshot;

import io.featurehub.client.utils.FeatureStateJson;
import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.sse.model.FeatureState;
import io.featurehub.sse.model.FeatureValueType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The features a snapshot server serves for one request, with their sha (feature-snapshot-protocol.yaml
 * encoding.feature_snapshot): {@code {"sha": "...", "features": [FeatureState, ...]}}.
 */
public class FeatureSnapshot {
  private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
  @Nullable private final String sha;
  @NotNull private final List<FeatureState> features;

  public FeatureSnapshot(@Nullable String sha, @NotNull List<FeatureState> features) {
    this.sha = sha;
    this.features = Collections.unmodifiableList(new ArrayList<>(features));
  }

  /** The snapshot's sha (encoding.snapshot_sha), or null if the server sent none: a reader never computes one. */
  public @Nullable String getSha() {
    return sha;
  }

  public @NotNull List<FeatureState> getFeatures() {
    return features;
  }

  /** The snapshot as JSON. */
  public @NotNull String toJson(@NotNull JavascriptObjectMapper mapper) {
    final Map<String, Object> body = new LinkedHashMap<>();

    if (sha != null) {
      body.put("sha", sha);
    }

    // "" is a value, which a mapper may leave out
    final FeatureStateJson.Writer writer = new FeatureStateJson.Writer(mapper);
    body.put("features", writer.writable(features));

    final String json = writer.write(body);

    if (json == null) {
      throw new IllegalStateException("unable to write the snapshot as JSON");
    }

    return json;
  }

  /**
   * Reads a snapshot (encoding.feature_snapshot.decoding): a JSON object with a {@code features} array and an
   * optional {@code sha}, or a bare array of features (no sha). Every feature needs an id, a key, a version and a
   * type; a version is never defaulted.
   *
   * @throws SnapshotFormatException for anything else, so the repository is left as it is
   */
  public static @NotNull FeatureSnapshot decode(@NotNull JavascriptObjectMapper mapper, @Nullable String json) {
    if (json == null) {
      throw new SnapshotFormatException("there is no snapshot");
    }

    final Object data;

    try {
      data = mapper.readValue(json, Object.class);
    } catch (Exception e) {
      // the parser's error quotes what it was given, so it is not kept (featurehub_edge.request_url.in_logs)
      throw new SnapshotFormatException("the snapshot is not JSON");
    }

    return decode(mapper, data);
  }

  /** Reads an already-decoded snapshot: a map, a list of features, or a FeatureSnapshot. */
  public static @NotNull FeatureSnapshot decode(@NotNull JavascriptObjectMapper mapper, @Nullable Object data) {
    if (data instanceof FeatureSnapshot) {
      return (FeatureSnapshot) data;
    }

    if (data instanceof String) {
      return decode(mapper, (String) data);
    }

    Object features;
    String sha = null;

    if (data instanceof Map) {
      final Map<?, ?> body = (Map<?, ?>) data;
      features = body.get("features");

      if (body.get("sha") instanceof String) {
        sha = (String) body.get("sha");
      }
    } else {
      features = data;
    }

    if (!(features instanceof List)) {
      throw new SnapshotFormatException("a snapshot needs an array of features");
    }

    for (Object feature : (List<?>) features) {
      check(feature);
    }

    features = withUuids((List<?>) features);
    final List<FeatureState> states;

    try {
      final String text = mapper.writeValueAsString(features);
      states = mapper.readFeatureStates(text == null ? "[]" : text);
    } catch (Exception e) {
      throw new SnapshotFormatException("the snapshot's features can't be read");
    }

    FeatureStateJson.restoreEmptyStrings((List<?>) features, states);
    return new FeatureSnapshot(sha, states);
  }

  /**
   * An id is any string in a snapshot (another SDK's local YAML features have ids such as "fe6e9d24"), but a UUID
   * here, so any other is replaced with a UUID made from it, always the same one. FeatureHub's own are all UUIDs.
   */
  private static List<Object> withUuids(List<?> features) {
    final List<Object> result = new ArrayList<>(features.size());

    for (Object feature : features) {
      final Map<Object, Object> f = new LinkedHashMap<>((Map<?, ?>) feature);
      f.computeIfPresent("id", (k, id) -> uuid(id));
      f.computeIfPresent("environmentId", (k, id) -> uuid(id));
      result.add(f);
    }

    return result;
  }

  private static String uuid(Object id) {
    final String text = id.toString();
    return UUID_TEXT.matcher(text).matches() ? text :
      UUID.nameUUIDFromBytes(text.getBytes(StandardCharsets.UTF_8)).toString();
  }

  private static void check(Object feature) {
    if (!(feature instanceof Map)) {
      throw new SnapshotFormatException("a feature in the snapshot is not an object");
    }

    final Map<?, ?> f = (Map<?, ?>) feature;

    for (String field : new String[] {"id", "key", "version", "type"}) {
      if (f.get(field) == null) {
        throw new SnapshotFormatException("a feature in the snapshot has no " + field);
      }
    }

    if (!(f.get("version") instanceof Number)) {
      throw new SnapshotFormatException("a feature in the snapshot has a version that is not a number");
    }

    if (FeatureValueType.fromValue(f.get("type").toString()) == null) {
      throw new SnapshotFormatException("a feature in the snapshot has an unknown type");
    }
  }
}
