package io.featurehub.sdk.yaml;

import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.utils.JsonText;
import io.featurehub.client.utils.SafeLog;
import io.featurehub.sse.model.FeatureState;
import io.featurehub.sse.model.FeatureValueType;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads a YAML file in the same {@code flagValues} format as {@link LocalYamlValueInterceptor}
 * and pushes the entries as {@link FeatureState} objects directly into the repository via
 * {@link InternalFeatureRepository#updateFeatures(List, String)} with source {@code "local-yaml-store"}.
 *
 * <p>The file is read exactly once at construction time (feature-store.yaml yaml.store). No watching is performed:
 * pair it with a {@link LocalYamlValueInterceptor} reading the same file, which supplies the values and picks up
 * edits. FeatureHub's features replace the store's when they arrive (the store's are version 0).
 *
 * <p>Each feature's {@code id} is a UUID made from the SHA-256 of its key, so it begins with the 8 hex digits the
 * other FeatureHub SDKs use as its id (they don't require a UUID), and its {@code environmentId} is the config's.
 */
public class LocalYamlFeatureStore {
  private static final Logger log = LoggerFactory.getLogger(LocalYamlFeatureStore.class);
  static final String SOURCE = "local-yaml-store";

  public LocalYamlFeatureStore(@NotNull FeatureHubConfig config) {
    this(config, null);
  }

  public LocalYamlFeatureStore(@NotNull FeatureHubConfig config, @Nullable String filename) {
    final UUID environmentId = config.getEnvironmentId();
    InternalFeatureRepository repository = config.getInternalRepository();
    if (repository == null) {
      log.warn("FeatureHubConfig is closed; LocalYamlFeatureStore will not load features");
      return;
    }

    Map<String, Object> flagValues = YamlLoader.readFlagValues(YamlLoader.resolve(filename), log);

    if (flagValues.isEmpty()) {
      return;
    }

    List<FeatureState> features = new ArrayList<>(flagValues.size());
    for (Map.Entry<String, Object> entry : flagValues.entrySet()) {
      String key = entry.getKey();
      Object raw = entry.getValue();
      FeatureValueType type = detectType(raw);
      Object value = convertValue(raw, type, key, repository);

      features.add(new FeatureState()
          .id(keyToId(key))
          .key(key)
          .version(0L)
          .environmentId(environmentId)
          .type(type)
          .value(value)
          .l(false));
    }

    log.debug("Pushing {} feature(s) from local YAML store into repository", features.size());
    repository.updateFeatures(features, SOURCE);
  }

  private static FeatureValueType detectType(@Nullable Object value) {
    if (value instanceof Boolean) {
      return FeatureValueType.BOOLEAN;
    }
    if (value instanceof String) {
      String s = (String) value;
      if (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false")) {
        return FeatureValueType.BOOLEAN;
      }
    }
    if (value == null) {
      return FeatureValueType.STRING;
    }
    if (value instanceof Number) {
      return FeatureValueType.NUMBER;
    }
    if (value instanceof String) {
      return FeatureValueType.STRING;
    }
    // Map, List, or any other non-scalar
    return FeatureValueType.JSON;
  }

  @Nullable
  private static Object convertValue(@Nullable Object value, FeatureValueType type, String key,
                                     InternalFeatureRepository repository) {
    switch (type) {
      case BOOLEAN:
        if (value instanceof Boolean) return value;
        return Boolean.parseBoolean(value.toString());
      case NUMBER:
        try {
          return new BigDecimal(value.toString());
        } catch (NumberFormatException e) {
          log.warn("the value of {} is not a number a feature can have, so it has no value", SafeLog.key(key));
          return null;
        }
      case STRING:
        return value == null ? null : value.toString();
      case JSON:
        try {
          return JsonText.write(repository.getJsonObjectMapper(), value);
        } catch (Exception e) {
          log.warn("Unable to turn the value of {} into JSON: {}", SafeLog.key(key), SafeLog.error(e));
          return null;
        }
      default:
        log.warn("Unhandled FeatureValueType {} for key {}", type, SafeLog.key(key));
        return null;
    }
  }

  /**
   * The id of a feature from the file (feature-store.yaml yaml.store.feature_per_entry.id): the other SDKs use the
   * first 8 hex digits of SHA-256(UTF-8 key), lowercase. Ids are UUIDs here, so it is the UUID of the first 16 bytes
   * of that hash, which begins with those 8 digits.
   */
  static UUID keyToId(String key) {
    try {
      MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
      byte[] hash = sha256.digest(key.getBytes(StandardCharsets.UTF_8));
      long msb = 0, lsb = 0;
      for (int i = 0; i < 8; i++) msb = (msb << 8) | (hash[i] & 0xFF);
      for (int i = 8; i < 16; i++) lsb = (lsb << 8) | (hash[i] & 0xFF);
      return new UUID(msb, lsb);
    } catch (NoSuchAlgorithmException e) {
      throw new RuntimeException("SHA-256 not available", e);
    }
  }
}
