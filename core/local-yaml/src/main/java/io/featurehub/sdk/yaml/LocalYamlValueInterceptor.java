package io.featurehub.sdk.yaml;

import io.featurehub.client.ExtendedFeatureValueInterceptor;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.utils.Conversion;
import io.featurehub.client.utils.SafeLog;
import io.featurehub.sse.model.FeatureState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Supplies feature values from a YAML file's {@code flagValues} map (feature-store.yaml yaml.interceptor), for local
 * development and testing.
 *
 * <ul>
 *   <li>It only matches keys in the file for features that exist: an interceptor never creates a flag. Pair it with a
 *   {@link LocalYamlFeatureStore} reading the same file to create them.</li>
 *   <li>It overrides locked features too.</li>
 *   <li>The value is converted to the feature's type; a null is no value for every type but BOOLEAN (false).</li>
 *   <li>With {@code watchForChanges}, the file is read again when its type, modification time or size changes,
 *   checked every 500ms.</li>
 * </ul>
 */
public class LocalYamlValueInterceptor implements ExtendedFeatureValueInterceptor {
  private static final Logger log = LoggerFactory.getLogger(LocalYamlValueInterceptor.class);
  static final String ENV_VAR = YamlLoader.ENV_VAR;
  static final String DEFAULT_FILE = YamlLoader.DEFAULT_FILE;
  static final long DEFAULT_WATCH_INTERVAL_MS = 500;

  private final File yamlFile;
  private final InternalFeatureRepository repository;
  private final AtomicReference<Map<String, Object>> flagValues = new AtomicReference<>(Collections.emptyMap());
  private volatile FileSignature lastSeen;

  ScheduledExecutorService watcher;

  public LocalYamlValueInterceptor(@NotNull FeatureHubConfig config,
                                   @Nullable String filename,
                                   boolean watchForChanges) {
    this(config, filename, watchForChanges, DEFAULT_WATCH_INTERVAL_MS);
  }

  LocalYamlValueInterceptor(@NotNull FeatureHubConfig config,
                            @Nullable String filename,
                            boolean watchForChanges,
                            long watchIntervalMs) {
    if (config.getInternalRepository() == null) {
      throw new RuntimeException("Cannot register interceptor with no internal repository");
    }
    this.repository = config.getInternalRepository();
    config.registerValueInterceptor(this);
    this.yamlFile = YamlLoader.resolve(filename);

    loadFile();

    if (watchForChanges) {
      startWatching(watchIntervalMs);
    }
  }

  public LocalYamlValueInterceptor(@NotNull FeatureHubConfig config,
                                   @Nullable String filename) {
    this(config, filename, false);
  }

  public LocalYamlValueInterceptor(@NotNull FeatureHubConfig config) {
    this(config, null, false);
  }

  void loadFile() {
    lastSeen = FileSignature.of(yamlFile);
    flagValues.set(YamlLoader.readFlagValues(yamlFile, log));
  }

  /** Reads the file again if its type, modification time or size has changed since it was last read. */
  void checkForChanges() {
    try {
      if (!FileSignature.of(yamlFile).equals(lastSeen)) {
        log.debug("Detected change in {}, reloading", yamlFile.getName());
        loadFile();
      }
    } catch (Exception e) {
      log.error("Failed to check {} for changes: {}", yamlFile.getAbsolutePath(), SafeLog.error(e));
    }
  }

  private void startWatching(long intervalMs) {
    watcher = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "featurehub-yaml-watcher");
      t.setDaemon(true);
      return t;
    });

    watcher.scheduleWithFixedDelay(this::checkForChanges, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
  }

  @Override
  public ValueMatch getValue(String key, InternalFeatureRepository repository, @Nullable FeatureState rawFeature) {
    if (rawFeature == null) {
      return null; // an interceptor never creates a flag
    }

    final Map<String, Object> values = flagValues.get();

    if (!values.containsKey(key)) {
      return null;
    }

    return new ValueMatch(true, Conversion.toTypedValue(rawFeature.getType(), values.get(key), key, this.repository));
  }

  @Override
  public void close() {
    if (watcher != null) {
      watcher.shutdownNow();
      watcher = null;
    }
  }

  /** What is checked for a change: whether it is a file, a directory or missing, its modification time and size. */
  static final class FileSignature {
    final int type;
    final long modified;
    final long size;

    private FileSignature(int type, long modified, long size) {
      this.type = type;
      this.modified = modified;
      this.size = size;
    }

    static FileSignature of(File file) {
      final int type = file.isFile() ? 1 : file.isDirectory() ? 2 : 0;
      return new FileSignature(type, file.lastModified(), type == 1 ? file.length() : 0);
    }

    @Override
    public boolean equals(Object o) {
      if (!(o instanceof FileSignature)) return false;
      FileSignature that = (FileSignature) o;
      return type == that.type && modified == that.modified && size == that.size;
    }

    @Override
    public int hashCode() {
      return Objects.hash(type, modified, size);
    }
  }
}
