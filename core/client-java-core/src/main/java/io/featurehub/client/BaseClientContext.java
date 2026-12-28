package io.featurehub.client;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.client.usage.FeatureHubUsageValue;
import io.featurehub.client.usage.UsageEvent;
import java.math.BigDecimal;
import io.featurehub.client.usage.UsageFeaturesCollection;
import io.featurehub.client.usage.UsageFeaturesCollectionContext;
import io.featurehub.sse.model.StrategyAttributeCountryName;
import io.featurehub.sse.model.StrategyAttributeDeviceName;
import io.featurehub.sse.model.StrategyAttributePlatformName;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class BaseClientContext implements InternalContext {
  private static final Logger log = LoggerFactory.getLogger(BaseClientContext.class);
  // a server evaluated context is given the connection that replaces a closed one (transport.replaced_connection)
  protected volatile EdgeService edgeService;

  public static final String USER_KEY = "userkey";
  public static final String SESSION_KEY = "session";
  public static final String COUNTRY_KEY = "country";
  public static final String DEVICE_KEY = "device";
  public static final String PLATFORM_KEY = "platform";
  public static final String VERSION_KEY = "version";
  protected final Map<String, List<String>> attributes = new ConcurrentHashMap<>();
  protected final InternalFeatureRepository repository;

  public BaseClientContext(InternalFeatureRepository repository, EdgeService edgeService) {
    this.repository = repository;
    this.edgeService = edgeService;
  }

  @Override
  public EdgeService getEdgeService() {
    return edgeService;
  }

  @Override
  public String get(String key, String defaultValue) {
    if (attributes.containsKey(key)) {
      final List<String> vals = attributes.get(key);
      return vals.isEmpty() ? defaultValue : vals.get(0);
    }

    return defaultValue;
  }

  @Override
  public @NotNull List<@NotNull String> getAttrs(String key, @NotNull String defaultValue) {
    final List<String> attrs = attributes.get(key);
    return attrs == null ? Arrays.asList(defaultValue) : attrs;
  }

  @Override
  public ClientContext userKey(String userKey) {
    attributes.put(USER_KEY, Collections.singletonList(userKey));
    return this;
  }

  @Override
  public ClientContext sessionKey(String sessionKey) {
    attributes.put(SESSION_KEY, Collections.singletonList(sessionKey));
    return this;
  }

  @Override
  public ClientContext country(StrategyAttributeCountryName countryName) {
    attributes.put(COUNTRY_KEY, Collections.singletonList(countryName.toString()));
    return this;
  }

  @Override
  public ClientContext device(StrategyAttributeDeviceName deviceName) {
    attributes.put(DEVICE_KEY, Collections.singletonList(deviceName.toString()));
    return this;
  }

  @Override
  public ClientContext platform(StrategyAttributePlatformName platformName) {
    attributes.put(PLATFORM_KEY, Collections.singletonList(platformName.toString()));
    return this;
  }

  @Override
  public ClientContext version(String version) {
    attributes.put(VERSION_KEY, Collections.singletonList(version));
    return this;
  }

  @Override
  public ClientContext attr(String name, String value) {
    attributes.put(name, Collections.singletonList(value));
    return this;
  }

  @Override
  public ClientContext attrs(String name, List<String> values) {
    attributes.put(name, values);
    return this;
  }

  @Override
  public ClientContext attrs(Map<String, List<String>> values) {
    attributes.clear();
    attributes.putAll(values);

    return this;
  }

  @Override
  public ClientContext attrsMerge(Map<String, List<String>> values) {
    attributes.putAll(values);

    return this;
  }

  @Override
  public void used(@NotNull EvaluatedFeature value) {
    final HashMap<String, List<String>> attrCopy = new HashMap<>(attributes);
    final String userKey = usageUserKey();

    // the user's context and the value are not logged (featurehub_edge.request_url.in_logs)
    log.trace("recording usage for {}", value.getFeatureState() == null ? "a feature" : SafeLog.key(value.getFeatureState().getKey()));

    repository.used(value, attrCopy, userKey);
  }

  /**
   * This uniquely identifies the user of this SDK if the SDK user has chosen to do so. It can be completely opaque
   * (e.g. sha of a user's email).
   *
   * @return null or unique identifier
   */
  @Nullable String usageUserKey() {
    return getAttr("session", getAttr("userkey"));
  }

  protected void recordFeatureChangedForUser(FeatureStateBase<?> feature) {
    feature.getValue(Object.class);

    final EvaluatedFeature result = feature.withContext(this).internalGetValue(null, false);

    if (result != null) { // we can't record the usage for a phantom flag
      repository.recordUsageEvent(repository.getUsageProvider().createUsageEventWithFeature(
        new FeatureHubUsageValue(result), attributes,
        usageUserKey()));
    }
  }

  protected void recordRelativeValuesForUser() {
    repository.recordUsageEvent(fillUsageCollection(repository.getUsageProvider().createUsageCollectionEvent()));
  }

  public <T extends UsageEvent> @NotNull T fillUsageCollection(@NotNull T event) {
    event.setUserKey(usageUserKey());

    if (event instanceof UsageFeaturesCollection) {
      ((UsageFeaturesCollection)event).setFeatureValues(
        repository.getFeatureKeys().stream().map((k) -> {
          final EvaluatedFeature result = repository.getFeat(k).withContext(this).internalGetValue(null, false);
          return result == null ? null : new FeatureHubUsageValue(result);
        }).filter(Objects::nonNull).collect(Collectors.toList()));
    }

    if (event instanceof UsageFeaturesCollectionContext) {
      ((UsageFeaturesCollectionContext)event).setAttributes(attributes);
    }

    return event;
  }

  @Override
  public <T extends UsageEvent> void recordUsageEvent(@NotNull T event) {
    repository.recordUsageEvent(fillUsageCollection(event));
  }

  @Override
  @Nullable public String getAttr(@NotNull String name, @Nullable String defaultVal) {
    String val = getAttr(name);
    return val == null ? defaultVal : val;
  }

  @Override
  @Nullable public String getAttr(@NotNull String name) {
    return attributes.containsKey(name) ? attributes.get(name).get(0) : null;
  }

  @Override
  @Nullable public List<String> getAttrs(@NotNull String name) {
    return attributes.getOrDefault(name, null);
  }

  @Override
  public Future<ClientContext> build() {
    return CompletableFuture.completedFuture(this);
  }

  @Override
  public ClientContext clear() {
    attributes.clear();
    return this;
  }

  @Override
  public Map<String, List<String>> context() {
    return Collections.unmodifiableMap(attributes);
  }

  @Override
  /**
   * rollout-strategies.yaml inputs.context.default_percentage_key: the session if there is one, else the user key; a
   * list is its values joined with ",". Null if neither is set (or it is empty).
   */
  public String defaultPercentageKey() {
    List<String> key = attributes.get(SESSION_KEY);

    if (key == null) {
      key = attributes.get(USER_KEY);
    }

    if (key == null) {
      return null;
    }

    final String joined = key.stream().map(k -> k == null ? "" : k).collect(Collectors.joining(","));

    return joined.isEmpty() ? null : joined;
  }

  @Override
  public @NotNull FeatureState<?> feature(String name) {
    return repository.getFeat(name).withContext(this);
  }

  @Override
  public @NotNull List<FeatureState<?>> allFeatures() {
    return repository.getFeatureKeys().stream()
      .map(f -> repository.getFeat(f).withContext(this))
      .collect(Collectors.toList());
  }

  @Override
  public @NotNull FeatureState<?> feature(Feature name) {
    return feature(name.name());
  }

  @Override
  public boolean isEnabled(Feature name) {
    return isEnabled(name.name());
  }

  @Override
  public boolean isEnabled(String name) {
    // we use this mechanism as it will return the state within the context (vs repository which might be different)
    return feature(name).isEnabled();
  }

  @Override
  public boolean isEnabled(Feature name, boolean defaultValue) {
    return isEnabled(name.name(), defaultValue);
  }

  @Override
  public boolean isEnabled(String name, boolean defaultValue) {
    return feature(name).isEnabled(defaultValue);
  }

  @Override
  public boolean getFlag(Feature name, boolean defaultValue) {
    return getFlag(name.name(), defaultValue);
  }

  @Override
  public boolean getFlag(String name, boolean defaultValue) {
    return feature(name).getFlag(defaultValue);
  }

  @Override
  public @Nullable String getString(Feature name, @Nullable String defaultValue) {
    return getString(name.name(), defaultValue);
  }

  @Override
  public @Nullable String getString(String name, @Nullable String defaultValue) {
    return feature(name).getString(defaultValue);
  }

  @Override
  public @Nullable BigDecimal getNumber(Feature name, @Nullable BigDecimal defaultValue) {
    return getNumber(name.name(), defaultValue);
  }

  @Override
  public @Nullable BigDecimal getNumber(String name, @Nullable BigDecimal defaultValue) {
    return feature(name).getNumber(defaultValue);
  }

  @Override
  public @Nullable String getRawJson(Feature name, @Nullable String defaultValue) {
    return getRawJson(name.name(), defaultValue);
  }

  @Override
  public @Nullable String getRawJson(String name, @Nullable String defaultValue) {
    return feature(name).getRawJson(defaultValue);
  }

  @Override
  public @Nullable <K> K getValue(Feature name, Class<K> clazz, @Nullable K defaultValue) {
    return getValue(name.name(), clazz, defaultValue);
  }

  @Override
  @SuppressWarnings("unchecked")
  public @Nullable <K> K getValue(String name, Class<K> clazz, @Nullable K defaultValue) {
    return ((FeatureState<K>) feature(name)).getValue(clazz, defaultValue);
  }

  @Override
  public boolean isSet(Feature name) {
    return isSet(name.name());
  }

  @Override
  public boolean isSet(String name) {
    // we use this mechanism as it will return the state within the context (vs repository which might be different)
    return feature(name).isSet();
  }

  @Override
  public boolean exists(Feature key) {
    return exists(key.name());
  }

  @Override
  public @NotNull FeatureRepository getRepository() {
    return repository;
  }

  @Override
  public boolean exists(String key) {
    return feature(key).exists();
  }

  @Override
  public void close() {
    edgeService.close();
  }
}
