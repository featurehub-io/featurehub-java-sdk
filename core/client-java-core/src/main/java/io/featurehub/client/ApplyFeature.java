package io.featurehub.client;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.sse.model.FeatureRolloutStrategy;
import io.featurehub.sse.model.FeatureRolloutStrategyAttribute;
import io.featurehub.sse.model.RolloutStrategyAttributeConditional;
import io.featurehub.sse.model.RolloutStrategyFieldType;
import io.featurehub.strategies.matchers.MatcherRepository;
import io.featurehub.strategies.matchers.StrategyMatcher;
import io.featurehub.strategies.percentage.PercentageCalculator;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Evaluates a feature's rollout strategies against a context, as featurehub-sdk-docs rollout-strategies.yaml (2.0.0)
 * specifies (its algorithm section), so every SDK and FeatureHub Edge put a user in the same bucket and match the same
 * attributes.
 */
public class ApplyFeature {
  private static final Logger log = LoggerFactory.getLogger(ApplyFeature.class);
  private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'");
  private final PercentageCalculator percentageCalculator;
  private final MatcherRepository matcherRepository;
  private final Clock clock;

  public ApplyFeature(PercentageCalculator percentageCalculator, MatcherRepository matcherRepository) {
    this(percentageCalculator, matcherRepository, Clock.systemUTC());
  }

  /**
   * @param clock - the clock used for "now" (a DATE or DATETIME attribute the context does not supply), so tests can
   *              fix the time
   */
  public ApplyFeature(PercentageCalculator percentageCalculator, MatcherRepository matcherRepository, Clock clock) {
    this.percentageCalculator = percentageCalculator;
    this.matcherRepository = matcherRepository;
    this.clock = clock;
  }

  public Applied applyFeature(List<FeatureRolloutStrategy> strategies, String key, String featureValueId,
                              ClientContext cac) {
    if (cac == null || strategies == null || strategies.isEmpty()) {
      return new Applied(false, null, null);
    }

    final Instant now = clock.instant();
    Integer percentage = null;
    String percentageKey = null;
    final Map<String, Integer> basePercentage = new HashMap<>();
    final String defaultPercentageKey = cac.defaultPercentageKey();
    final boolean hasDefaultKey = defaultPercentageKey != null && !defaultPercentageKey.isEmpty();

    for (FeatureRolloutStrategy rsi : strategies) {
      // a null percentage is 0, null attributes and percentage attributes are empty (inputs.nullable_fields)
      final int rsiPercentage = rsi.getPercentage() == null ? 0 : rsi.getPercentage();
      final List<FeatureRolloutStrategyAttribute> attributes =
        rsi.getAttributes() == null ? Collections.emptyList() : rsi.getAttributes();
      final List<String> percentageAttributes =
        rsi.getPercentageAttributes() == null ? Collections.emptyList() : rsi.getPercentageAttributes();
      final boolean hasAttributes = !attributes.isEmpty();

      if (rsiPercentage != 0 && (hasDefaultKey || !percentageAttributes.isEmpty())) {
        final String newPercentageKey = determinePercentageKey(cac, defaultPercentageKey, percentageAttributes);

        final int basePercentageVal = basePercentage.computeIfAbsent(newPercentageKey, (k) -> 0);

        // the percentage is only recalculated when the percentage key changes
        if (percentage == null || !newPercentageKey.equals(percentageKey)) {
          percentageKey = newPercentageKey;
          percentage = percentageCalculator.determineClientPercentage(percentageKey, featureValueId);
          log.trace("percentage for {} calculated at {}", SafeLog.key(key), percentage);
        }

        // percentage only strategies stack, one with attributes compares against its own percentage alone
        final int useBasePercentage = hasAttributes ? 0 : basePercentageVal;

        if (percentage <= (useBasePercentage + rsiPercentage)) {
          if (!hasAttributes || matchAttributes(cac, attributes, now)) {
            return new Applied(true, rsi.getValue(), rsi.getId());
          }
        }

        if (!hasAttributes) {
          basePercentage.put(percentageKey, basePercentage.get(percentageKey) + rsiPercentage);
        }
      }

      if (rsiPercentage == 0 && hasAttributes && matchAttributes(cac, attributes, now)) {
        return new Applied(true, rsi.getValue(), rsi.getId());
      }
    }

    return new Applied(false, null, null);
  }

  /**
   * algorithm.attributes_match: every attribute must match (AND).
   */
  private boolean matchAttributes(@NotNull ClientContext cac, @NotNull List<FeatureRolloutStrategyAttribute> attributes,
                                  @NotNull Instant now) {
    for (FeatureRolloutStrategyAttribute attr : attributes) {
      List<String> supplied = attr.getFieldName() == null ? null : cac.getAttrs(attr.getFieldName());

      // a DATE or DATETIME the context does not supply is now, in UTC; so is an empty list for an attribute named
      // "now" (in any case). Never because the supplied elements did not convert.
      if (supplied == null || (supplied.isEmpty() && "now".equalsIgnoreCase(attr.getFieldName()))) {
        if (attr.getType() == RolloutStrategyFieldType.DATE) {
          supplied = Collections.singletonList(
            DateTimeFormatter.ISO_LOCAL_DATE.format(LocalDate.ofInstant(now, ZoneOffset.UTC)));
        } else if (attr.getType() == RolloutStrategyFieldType.DATETIME) {
          supplied = Collections.singletonList(
            DATE_TIME.format(OffsetDateTime.ofInstant(now, ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS)));
        }
      }

      if (supplied == null) {
        return false;
      }

      // elements that do not convert to the attribute's type are dropped, as if not supplied; with none left the
      // attribute does not match, whatever the conditional
      final StrategyMatcher matcher = matcherRepository.findMatcher(attr);
      final List<String> elements = supplied.stream()
        .filter(Objects::nonNull)
        .filter(matcher::converts)
        .collect(Collectors.toList());

      if (elements.isEmpty()) {
        return false;
      }

      // NOT_EQUALS and EXCLUDES need EVERY element (none of the user's values is excluded), the others ANY one. Each
      // element is judged by the type's own NOT_EQUALS / EXCLUDES, never as "not EQUALS / INCLUDES", so a conditional
      // a type does not support (NUMBER EXCLUDES) still never matches
      final boolean negative = attr.getConditional() == RolloutStrategyAttributeConditional.NOT_EQUALS ||
        attr.getConditional() == RolloutStrategyAttributeConditional.EXCLUDES;

      final boolean matched = negative
        ? elements.stream().allMatch(sv -> matcher.match(sv, attr))
        : elements.stream().anyMatch(sv -> matcher.match(sv, attr));

      if (!matched) {
        return false;
      }
    }

    return true;
  }

  /**
   * algorithm.percentage_key_for: the default key, or for each named attribute its value (a list joined with ",") if
   * it is JavaScript-truthy, else "&lt;none&gt;", joined with "$".
   */
  private String determinePercentageKey(@NotNull ClientContext cac, @Nullable String defaultPercentageKey,
                                        @NotNull List<String> percentageAttributes) {
    if (percentageAttributes.isEmpty()) {
      return defaultPercentageKey;
    }

    return percentageAttributes.stream()
      .map(pa -> {
        final List<String> value = cac.getAttrs(pa);

        // js_truthy: absent and "" are not, a list (even an empty one) is. Attributes are held as lists, so a list of
        // one is read as that single value
        if (value == null || (value.size() == 1 && (value.get(0) == null || value.get(0).isEmpty()))) {
          return "<none>";
        }

        return value.stream().map(v -> v == null ? "" : v).collect(Collectors.joining(","));
      })
      .collect(Collectors.joining("$"));
  }
}
