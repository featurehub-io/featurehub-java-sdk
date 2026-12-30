package io.featurehub.client.utils;

import io.featurehub.javascript.JavascriptObjectMapper;
import io.featurehub.sse.model.FeatureEnvironmentCollection;
import io.featurehub.sse.model.FeatureRolloutStrategy;
import io.featurehub.sse.model.FeatureState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Writes features as JSON keeping their "" values. The empty string is a value (a string feature, or a strategy,
 * set to it), but a mapper may leave empty values out: the Jackson 2 one does, in objects and maps alike. Reading
 * JSON keeps them, so only writing (and copying through JSON) needs this.
 */
public final class FeatureStateJson {
  private FeatureStateJson() {
  }

  /**
   * Reads a JSON array of features. featurehub-protocol.yaml encoding.feature_state.required_fields: a feature whose
   * version is not a number ("5" included, which a mapper would turn into 5) is read with no version, so it is
   * invalid and skipped, and the others are applied. A version that cannot be read would otherwise fail them all.
   */
  public static @NotNull List<FeatureState> readFeatures(@NotNull JavascriptObjectMapper mapper,
                                                         @NotNull String json) throws IOException {
    final Object raw = mapper.readValue(json, Object.class);

    if (!(raw instanceof List) || !withoutInvalidVersions((List<?>) raw)) {
      return mapper.readFeatureStates(json);
    }

    final String text = mapper.writeValueAsString(raw);
    final List<FeatureState> states = mapper.readFeatureStates(text == null ? "[]" : text);
    restoreEmptyStrings((List<?>) raw, states);
    return states;
  }

  /** Reads one feature, as {@link #readFeatures} does each. */
  public static @NotNull FeatureState readFeature(@NotNull JavascriptObjectMapper mapper,
                                                  @NotNull String json) throws IOException {
    final Object raw = mapper.readValue(json, Object.class);

    if (!(raw instanceof Map) || !withoutInvalidVersions(Collections.singletonList(raw))) {
      return mapper.readValue(json, FeatureState.class);
    }

    final String text = mapper.writeValueAsString(raw);
    final FeatureState state = mapper.readValue(text == null ? "{}" : text, FeatureState.class);
    restoreEmptyStrings(Collections.singletonList(raw), Collections.singletonList(state));
    return state;
  }

  /**
   * Reads FeatureHub's environments, already decoded as raw, as {@link #readFeatures} does each one's features.
   */
  public static @NotNull List<FeatureEnvironmentCollection> readFeatureCollection(
      @NotNull JavascriptObjectMapper mapper, @NotNull String json, @NotNull List<?> raw) throws IOException {
    boolean changed = false;

    for (Object environment : raw) {
      if (environment instanceof Map && ((Map<?, ?>) environment).get("features") instanceof List) {
        changed = withoutInvalidVersions((List<?>) ((Map<?, ?>) environment).get("features")) || changed;
      }
    }

    if (!changed) {
      return mapper.readFeatureCollection(json);
    }

    final String text = mapper.writeValueAsString(raw);
    final List<FeatureEnvironmentCollection> environments = mapper.readFeatureCollection(text == null ? "[]" : text);
    int index = 0;

    for (Object environment : raw) {
      if (environment == null) {
        continue;
      }

      final Object features = ((Map<?, ?>) environment).get("features");
      final FeatureEnvironmentCollection read = index < environments.size() ? environments.get(index) : null;

      if (features instanceof List && read != null && read.getFeatures() != null) {
        restoreEmptyStrings((List<?>) features, read.getFeatures());
      }

      index++;
    }

    return environments;
  }

  /** @return whether any feature's version that is not a number was taken out */
  @SuppressWarnings("unchecked")
  private static boolean withoutInvalidVersions(@NotNull List<?> features) {
    boolean changed = false;

    for (Object feature : features) {
      if (feature instanceof Map) {
        final Object version = ((Map<?, ?>) feature).get("version");

        if (version != null && !(version instanceof Number)) {
          ((Map<Object, Object>) feature).put("version", null);
          changed = true;
        }
      }
    }

    return changed;
  }

  /** Features as a JSON array, "" values included; null if they can't be written. */
  public static @Nullable String writeFeatures(@NotNull JavascriptObjectMapper mapper,
                                               @NotNull List<FeatureState> features) {
    final Writer writer = new Writer(mapper);
    return writer.write(writer.writable(features));
  }

  /**
   * Copies features through JSON, keeping their "" values: the copies share nothing with the features.
   */
  public static @NotNull List<FeatureState> copy(@NotNull JavascriptObjectMapper mapper,
                                                 @NotNull List<FeatureState> features) throws IOException {
    final String json = mapper.writeValueAsString(features);
    final List<FeatureState> copies = json == null ? new ArrayList<>() : mapper.readFeatureStates(json);
    copyEmptyStrings(features, copies);
    return copies;
  }

  /**
   * Writes a body that holds features, keeping their "" values: {@link #writable(FeatureState)} gives each feature
   * to put in the body, and {@link #write(Object)} writes it.
   */
  public static final class Writer {
    private final JavascriptObjectMapper mapper;
    // written in place of "", then put back: it can't occur otherwise
    private final String empty = "fh-empty-string-" + UUID.randomUUID();
    private boolean used;

    public Writer(@NotNull JavascriptObjectMapper mapper) {
      this.mapper = mapper;
    }

    public @NotNull List<Object> writable(@NotNull List<FeatureState> features) {
      final List<Object> writable = new ArrayList<>(features.size());

      for (FeatureState feature : features) {
        writable.add(writable(feature));
      }

      return writable;
    }

    /**
     * The feature to write: as it is, or if it or one of its strategies has "" as its value, as a map with a
     * placeholder for it.
     */
    @SuppressWarnings("unchecked")
    public @NotNull Object writable(@NotNull FeatureState feature) {
      if (!hasEmptyString(feature)) {
        return feature;
      }

      final Map<String, Object> written;

      try {
        final String json = mapper.writeValueAsString(feature);

        if (json == null) {
          throw new IOException("the mapper wrote nothing");
        }

        written = new LinkedHashMap<>(mapper.readMapValue(json));
      } catch (IOException e) {
        throw new IllegalStateException("unable to write the feature " + feature.getKey() + " as JSON", e);
      }

      used = true;

      if ("".equals(feature.getValue())) {
        written.put("value", empty);
      }

      final List<FeatureRolloutStrategy> strategies = feature.getStrategies();

      if (strategies != null && written.get("strategies") instanceof List) {
        final List<Object> writtenStrategies = new ArrayList<>((List<Object>) written.get("strategies"));

        for (int i = 0; i < strategies.size() && i < writtenStrategies.size(); i++) {
          if ("".equals(strategies.get(i).getValue()) && writtenStrategies.get(i) instanceof Map) {
            final Map<String, Object> strategy = new LinkedHashMap<>((Map<String, Object>) writtenStrategies.get(i));
            strategy.put("value", empty);
            writtenStrategies.set(i, strategy);
          }
        }

        written.put("strategies", writtenStrategies);
      }

      return written;
    }

    /** The body as JSON, with "" back in place of the placeholders; null if it can't be written. */
    public @Nullable String write(@Nullable Object body) {
      final String json = mapper.writeValueAsString(body);
      return json == null || !used ? json : json.replace("\"" + empty + "\"", "\"\"");
    }
  }

  static boolean hasEmptyString(@NotNull FeatureState feature) {
    if ("".equals(feature.getValue())) {
      return true;
    }

    final List<FeatureRolloutStrategy> strategies = feature.getStrategies();
    return strategies != null && strategies.stream().anyMatch(s -> "".equals(s.getValue()));
  }

  /**
   * Puts back in copies of features the "" values (of the features and their strategies) that copying them through
   * JSON may have left out.
   */
  public static void copyEmptyStrings(@NotNull List<FeatureState> originals, @NotNull List<FeatureState> copies) {
    for (int i = 0; i < originals.size() && i < copies.size(); i++) {
      final FeatureState original = originals.get(i);
      final FeatureState copy = copies.get(i);

      if ("".equals(original.getValue())) {
        copy.setValue("");
      }

      if (original.getStrategies() != null && copy.getStrategies() != null) {
        for (int j = 0; j < original.getStrategies().size() && j < copy.getStrategies().size(); j++) {
          if ("".equals(original.getStrategies().get(j).getValue())) {
            copy.getStrategies().get(j).setValue("");
          }
        }
      }
    }
  }

  /**
   * Puts back in features read from parsed JSON (maps, as a mapper reads them) the "" values that writing them again
   * for reading may have left out.
   */
  public static void restoreEmptyStrings(@NotNull List<?> parsed, @NotNull List<FeatureState> features) {
    for (int i = 0; i < parsed.size() && i < features.size(); i++) {
      if (!(parsed.get(i) instanceof Map)) {
        continue;
      }

      final Map<?, ?> feature = (Map<?, ?>) parsed.get(i);
      final FeatureState state = features.get(i);

      if ("".equals(feature.get("value"))) {
        state.setValue("");
      }

      if (feature.get("strategies") instanceof List && state.getStrategies() != null) {
        final List<?> strategies = (List<?>) feature.get("strategies");

        for (int j = 0; j < strategies.size() && j < state.getStrategies().size(); j++) {
          if (strategies.get(j) instanceof Map && "".equals(((Map<?, ?>) strategies.get(j)).get("value"))) {
            state.getStrategies().get(j).setValue("");
          }
        }
      }
    }
  }
}
