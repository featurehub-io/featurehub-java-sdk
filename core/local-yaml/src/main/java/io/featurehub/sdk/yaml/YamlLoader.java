package io.featurehub.sdk.yaml;

import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.utils.SafeLog;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;

import java.io.File;
import java.io.FileInputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared utility for loading the {@code flagValues} map from a YAML file (feature-store.yaml yaml.file).
 */
class YamlLoader {
  static final String ENV_VAR = "FEATUREHUB_LOCAL_YAML";
  static final String DEFAULT_FILE = "featurehub-features.yaml";

  private YamlLoader() {}

  /**
   * The file to read: the filename given; else the FEATUREHUB_LOCAL_YAML environment variable (trimmed, if not
   * empty); else featurehub-features.yaml in the current directory.
   */
  static @NotNull File resolve(@Nullable String filename) {
    if (filename != null) {
      return new File(filename);
    }

    final String configured = FeatureHubConfig.getConfig(ENV_VAR);

    if (configured != null && !configured.trim().isEmpty()) {
      return new File(configured.trim());
    }

    return new File(DEFAULT_FILE);
  }

  /**
   * Reads the file at {@code yamlFile} and returns the contents of the top-level {@code flagValues} map. A missing,
   * unreadable or malformed file, or one without a flagValues map, gives no values (logged).
   */
  @SuppressWarnings("unchecked")
  static Map<String, Object> readFlagValues(File yamlFile, Logger log) {
    if (!yamlFile.isFile()) {
      log.debug("YAML file {} not found, no values loaded", yamlFile.getAbsolutePath());
      return Collections.emptyMap();
    }

    try (FileInputStream fis = new FileInputStream(yamlFile)) {
      // a key given twice is refused: SnakeYAML would otherwise warn of it itself, through java.util.logging (standard
      // error by default), quoting the key (featurehub-protocol.yaml featurehub_edge.request_url.in_logs)
      final LoaderOptions options = new LoaderOptions();
      options.setAllowDuplicateKeys(false);
      final Object data = new Yaml(options).load(fis);

      if (data instanceof Map && ((Map<?, ?>) data).get("flagValues") instanceof Map) {
        final Map<String, Object> values = new LinkedHashMap<>();

        ((Map<Object, Object>) ((Map<?, ?>) data).get("flagValues"))
          .forEach((k, v) -> values.put(String.valueOf(k), normalise(v)));

        log.debug("Loaded {} feature value(s) from {}", values.size(), yamlFile.getName());
        return values;
      } else {
        log.warn("No flagValues map found in {}", yamlFile.getAbsolutePath());
        return Collections.emptyMap();
      }
    } catch (MarkedYAMLException e) {
      // the parser's message can quote the file, so only the kind of error and its line (request_url.in_logs)
      final Mark mark = e.getProblemMark() != null ? e.getProblemMark() : e.getContextMark();
      log.error("Failed to load YAML file {}: {}{}", yamlFile.getAbsolutePath(), SafeLog.error(e),
        mark == null ? "" : " at line " + (mark.getLine() + 1));
      return Collections.emptyMap();
    } catch (Exception e) {
      log.error("Failed to load YAML file {}: {}", yamlFile.getAbsolutePath(), SafeLog.error(e));
      return Collections.emptyMap();
    }
  }

  /**
   * A whole-number float (1.0) is read as an integer, as JavaScript does, so that it becomes "1" as a string or in
   * JSON (feature-store.yaml yaml.file.yaml_numbers). Maps and lists are normalised all the way down.
   */
  @SuppressWarnings("unchecked")
  static Object normalise(Object value) {
    if (value instanceof Double || value instanceof Float) {
      final double d = ((Number) value).doubleValue();

      if (!Double.isInfinite(d) && !Double.isNaN(d) && d == Math.rint(d)) {
        final BigInteger whole = new BigDecimal(d).toBigInteger();
        return whole.bitLength() < 64 ? (Object) whole.longValue() : whole;
      }
    } else if (value instanceof Map) {
      final Map<Object, Object> result = new LinkedHashMap<>();
      ((Map<Object, Object>) value).forEach((k, v) -> result.put(k, normalise(v)));
      return result;
    } else if (value instanceof List) {
      final List<Object> result = new ArrayList<>();
      ((List<Object>) value).forEach(v -> result.add(normalise(v)));
      return result;
    }

    return value;
  }
}
