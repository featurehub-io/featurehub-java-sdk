package io.featurehub.client;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.sse.model.FeatureValueType;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * This class is just the base class to avoid a lot of duplication effort and to ensure the
 * maximum performance for each feature in updating its listeners and knowing what type it is.
 */
public class FeatureStateBase<K> implements FeatureState<K> {
  private static final Logger log = LoggerFactory.getLogger(FeatureStateBase.class);
  protected final TopFeatureState feature;
  protected final FeatureStateBase<K> top;
  protected final List<FeatureListener> listeners;
  protected InternalContext context;
  protected FeatureStateBase<K> parentHolder;
  protected final InternalFeatureRepository repository;

  // any levels of the hierarchy always point to this object
  class TopFeatureState {
    public io.featurehub.sse.model.FeatureState fs;
    public String key;  // we always keep this in case the state gets reset to null

    public TopFeatureState(String key) {
      this.key = key;
    }
  }

  // if this is a child
  public FeatureStateBase(
    @NotNull InternalFeatureRepository repository,
    @NotNull FeatureStateBase<K> parentHolder) {
    this.repository = repository;
    this.parentHolder = parentHolder;
    feature = parentHolder.feature;

    top = top();
    listeners = top.listeners;
  }

  // this is exclusively for internal analytic copying
  protected FeatureStateBase(@NotNull InternalFeatureRepository repository, @NotNull String key,
                             @Nullable io.featurehub.sse.model.FeatureState featureState) {
    this.repository = repository;
    this.parentHolder = null;
    this.feature = new TopFeatureState(key);
    this.feature.fs = featureState;
    top = this;
    this.listeners = new ArrayList<>();
  }

  // this is for a new FeatureStateBase
  public FeatureStateBase(@NotNull InternalFeatureRepository repository, String key) {
    this.repository = repository;
    this.feature = new TopFeatureState(key);
    top = this;
    this.listeners = new ArrayList<>();
  }

  public FeatureStateBase<K> withContext(InternalContext context) {
    final FeatureStateBase<K> copy = _copy();
    copy.context = context;
    return copy;
  }

  // should only be used in constructor and is set once
  @NotNull protected FeatureStateBase<K> top() {
    if (parentHolder == null) {
      return this;
    }

    return parentHolder.top();
  }

  protected void notifyListeners() {
    listeners.forEach((sl) -> repository.execute(() -> sl.notify(this)));
  }

  public String getId() {
    return idOf(feature.fs);
  }

  // a feature that didn't come from FeatureHub may have no id
  private static String idOf(@Nullable io.featurehub.sse.model.FeatureState fs) {
    return fs == null || fs.getId() == null ? "" : fs.getId().toString();
  }

  @Nullable
  public UUID getEnvironmentId() { return feature.fs == null ? null : feature.fs.getEnvironmentId(); }

  @Override
  public @NotNull String getKey() {
    return feature.fs == null ? feature.key : feature.fs.getKey();
  }

  @Override
  public boolean isLocked() {
    return feature.fs != null && Boolean.TRUE.equals(feature.fs.getL());
  }

  @Override
  public String getString() {
    return getAsString(FeatureValueType.STRING);
  }

  @Override
  @Deprecated
  public Boolean getBoolean() {
    return getFlag();
  }

  @Override
  public Boolean getFlag() {
    EvaluatedFeature val = internalGetValue(FeatureValueType.BOOLEAN, true);

    if (val == null || val.getValue() == null) {
      return null;
    }

    if (val.getValue() instanceof String) {
      return "true".equalsIgnoreCase(val.getValue().toString());
    }

    return Boolean.TRUE.equals(val.getValue());
  }

  @Override
  @Nullable public FeatureValueType getType() {
    return (feature.fs == null) ? null : feature.fs.getType();
  }

  @Override
  public @NotNull Map<String, String> featureProperties() {
    final TopFeatureState topFeature = top().feature;

    if (topFeature == null || topFeature.fs == null) return new LinkedHashMap<>();

    return (topFeature.fs.getFeatureProperties() == null) ? new LinkedHashMap<>() : topFeature.fs.getFeatureProperties();
  }

  public EvaluatedFeature getUsageFreeValue() {
    return internalGetValue(null, false);
  }

  @Override
  public @Nullable Object getValue() {
    final EvaluatedFeature result = internalGetValue(null, true);
    return result == null ? null : result.getValue();
  }

  @Override
  public K getValue(Class<K> clazz) {
    final EvaluatedFeature result = internalGetValue(null, true);

    return result == null ? null : clazz.cast(result.getValue());
  }

  @Nullable
  public EvaluatedFeature internalGetValue(@Nullable FeatureValueType passedType, boolean triggerUsage) {
    // we try and use interceptors first, as they accept phantom features
    io.featurehub.sse.model.FeatureState fs = feature.fs;

    // the interceptor can trigger even on invalid feature keys, so we need to be able to track it
    ExtendedFeatureValueInterceptor.ValueMatch vm = repository.findIntercept(feature.key, feature.fs);

    // was there an overridden value?
    if (vm.matched) {
      final EvaluatedFeature result = EvaluatedFeature.from(fs, vm.value);

      // did we want to trigger usage and is this a real feature? We never trigger usage for intercepted features that have
      // no actual feature
      return (triggerUsage && fs != null) ? used(result) : result;
    }

    // are we a phantom feature? if so we don't know how to do anything with this, so we return
    // next if they have asked for say a BOOLEAN and we are a JSON feature, thats nonsense, return null
    if (fs == null || (passedType != null && fs.getType() != passedType)) {
      if (fs == null && triggerUsage) {
        repository.readNotHeld(feature.key);
      }

      return null;
    }

    if (context != null && fs.getStrategies() != null && !fs.getStrategies().isEmpty()) {
      final Applied applied =
        repository.applyFeature(
          fs.getStrategies(), feature.key, idOf(fs), context);

      log.trace("feature {} matched: {}", SafeLog.key(feature.key), applied.isMatched());
      if (applied.isMatched()) {
        final EvaluatedFeature result = EvaluatedFeature.from(fs, applied.getValue(), applied.getStrategyId());

        return triggerUsage ? used(result) : result;
      }
    }

    final EvaluatedFeature result = EvaluatedFeature.from(fs);

    return triggerUsage ? used(result) : result;
  }

  EvaluatedFeature used(@NotNull EvaluatedFeature value) {
    if (context != null) {
      context.used(value);
    } else {
      log.trace("calling repository used with {}", SafeLog.key(feature.key));
      repository.used(value, null, null);
    }

    return value;
  }

  private String getAsString(FeatureValueType type) {
    EvaluatedFeature value = internalGetValue(type, true);
    return value == null || value.isNull() ? null : value.getValue().toString();
  }

  @Override
  public BigDecimal getNumber() {
    EvaluatedFeature value = internalGetValue(FeatureValueType.NUMBER, true);

    try {
      return (value == null) || value.isNull() ? null : (value.getValue() instanceof BigDecimal ? ((BigDecimal)value.getValue())
        : new BigDecimal(value.getValue().toString()));
    } catch (Exception e) {
      // its value is not logged: a damaged answer can have a URL there (featurehub_edge.request_url.in_logs)
      log.warn("[featurehub-sdk] the value of {} is not a number", SafeLog.key(feature.key));
      return null; // ignore conversion failures
    }
  }

  @Override
  public String getRawJson() {
    return getAsString(FeatureValueType.JSON);
  }

  @Override
  public <T> T getJson(Class<T> type) {
    String rawJson = getRawJson();

    try {
      return rawJson == null ? null : repository.getJsonObjectMapper().readValue(rawJson, type);
    } catch (IOException e) {
      // the decoder's error can quote the value, so only its kind is logged
      log.warn("[featurehub-sdk] unable to read the JSON value of {}: {}", SafeLog.key(feature.key), SafeLog.error(e));
      return null;
    }
  }

  @Override
  public boolean isEnabled() {
    return getFlag() == Boolean.TRUE;
  }

  @Override
  public boolean isSet() {
    EvaluatedFeature value = internalGetValue(null, true);
    return value != null && !value.isNull();
  }

  @Override
  public FeatureListenerHandler addListener(final @NotNull FeatureListener listener) {
    FeatureListener midListener = listener;
    if (context != null) {
      midListener = (fs) -> listener.notify(this);
    }

    listeners.add(midListener);

    final FeatureListener finalListener = midListener;

    return () -> {
      listeners.remove(finalListener);
    };
  }

  // stores the feature state and triggers notifyListeners if anything changed
  // should notify actually be inside the listener code? given contexts?
  public FeatureState<K> setFeatureState(io.featurehub.sse.model.FeatureState featureState) {
    if (featureState == null) {
      boolean changed = feature.fs != null;
      feature.fs = featureState;
      if (changed) {
        notifyListeners();
      }
      return this;
    }

    feature.key = featureState.getKey();

    final io.featurehub.sse.model.FeatureState old = feature.fs;
    Object oldValue = old == null ? null : old.getValue();
    boolean wasLocked = isLocked();
    feature.fs = featureState;
    Object value = convertToRespectiveType(featureState);
    // featurehub-protocol.yaml repository.feature_changes: with strategies, the value for a context can change when
    // they do, or when only the id does, as percentages are worked out from it
    final boolean evaluatesDifferently = old != null && (
      !FeatureStateUtils.sameStrategies(old.getStrategies(), featureState.getStrategies()) ||
        (!Objects.equals(old.getId(), featureState.getId()) &&
          !FeatureStateUtils.sameStrategies(featureState.getStrategies(), null)));
    if (FeatureStateUtils.changed(oldValue, value) || wasLocked != isLocked() || evaluatesDifferently) {
      notifyListeners();
    }
    return this;
  }

  @Nullable
  private Object convertToRespectiveType(io.featurehub.sse.model.FeatureState featureState) {
    if (featureState.getValue() == null || featureState.getType() == null) {
      return null;
    }

    try {
      switch (featureState.getType()) {
        case BOOLEAN:
          return Boolean.parseBoolean(featureState.getValue().toString());
        case STRING:
        case JSON:
          return featureState.getValue().toString();
        case NUMBER:
          return new BigDecimal(featureState.getValue().toString());
      }
    } catch (Exception ignored) {
    }

    return null;
  }

  protected FeatureState<K> copy() {
    return _copy();
  }

  protected FeatureState<K> usageCopy() {
    return new FeatureStateBase<K>(repository, feature.key, feature.fs);
  }

  protected FeatureStateBase<K> _copy() {
    return new FeatureStateBase<>(repository, this);
  }

  public boolean exists() {
    return feature.fs != null && feature.fs.getVersion() != null && feature.fs.getVersion() != -1;
  }

  protected FeatureValueType type() {
    return feature.fs == null ? null : feature.fs.getType();
  }

  @Override
  public String toString() {
    Object value = feature.fs == null ? null : feature.fs.getValue();
    return value == null ? null : value.toString();
  }
}
