package io.featurehub.client;

import io.featurehub.sse.model.StrategyAttributeWellKnownNames;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Turns an evaluation context in map form (an OpenFeature context: the user key under {@code targetingKey}) into
 * FeatureHub attributes, each a list of strings (featurehub-protocol.yaml encoding.evaluation_context).
 *
 * <ul>
 *   <li>entries with a null value are skipped</li>
 *   <li>{@code targetingKey} or {@code userkey} (in any case) becomes {@code userkey}</li>
 *   <li>the well-known names (device, country, platform, session, version) are recognised in any case and written
 *   lowercase; any other key is kept as it is</li>
 *   <li>values may be strings, numbers, booleans, date-times, or lists of those; anything else is an
 *   {@link InvalidContextException}</li>
 *   <li>userkey comes first, then the others in the order given</li>
 * </ul>
 */
public final class EvaluationContextMapper {
  private static final Set<String> WELL_KNOWN = new HashSet<>();
  private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT);

  static {
    for (StrategyAttributeWellKnownNames name : StrategyAttributeWellKnownNames.values()) {
      WELL_KNOWN.add(name.toString().toLowerCase(Locale.ROOT));
    }
  }

  private EvaluationContextMapper() {
  }

  public static @NotNull Map<String, List<String>> map(@Nullable Map<String, ?> context) {
    final Map<String, List<String>> result = new LinkedHashMap<>();

    if (context == null) {
      return result;
    }

    List<String> userKey = null;

    for (Map.Entry<String, ?> entry : context.entrySet()) {
      if (entry.getValue() == null || entry.getKey() == null) {
        continue;
      }

      final String lower = entry.getKey().toLowerCase(Locale.ROOT);
      final List<String> values = wireValues(entry.getKey(), entry.getValue());

      if (lower.equals("targetingkey") || lower.equals("userkey")) {
        userKey = values;
      } else if (WELL_KNOWN.contains(lower)) {
        result.put(lower, values);
      } else {
        result.put(entry.getKey(), values);
      }
    }

    if (userKey == null) {
      return result;
    }

    final Map<String, List<String>> ordered = new LinkedHashMap<>();
    ordered.put("userkey", userKey);
    ordered.putAll(result);
    return ordered;
  }

  private static List<String> wireValues(String key, Object value) {
    final List<String> values = new ArrayList<>();

    if (value instanceof Collection || value instanceof Object[]) {
      final Iterable<?> items = value instanceof Collection ? (Collection<?>) value : java.util.Arrays.asList((Object[]) value);

      for (Object item : items) {
        if (item instanceof Collection || item instanceof Map || item instanceof Object[]) {
          throw new InvalidContextException("the context's " + key + " holds a value that is not a string, number, boolean or date-time");
        }

        if (item != null) {
          values.add(wireValue(key, item));
        }
      }
    } else {
      values.add(wireValue(key, value));
    }

    return values;
  }

  /**
   * featurehub-protocol.yaml encoding.evaluation_context.wire_value: a date-time is UTC to the second, a number is
   * written as JavaScript's String(n) writes it (3.0 is "3"), a boolean is true or false and a string is as it is.
   */
  public static @NotNull String wireValue(@NotNull String key, @NotNull Object value) {
    if (value instanceof String) {
      return (String) value;
    }

    if (value instanceof Boolean) {
      return value.toString();
    }

    if (value instanceof Number) {
      return number((Number) value);
    }

    final Instant instant = instant(value);

    if (instant != null) {
      return SECONDS.format(instant.truncatedTo(ChronoUnit.SECONDS).atOffset(java.time.ZoneOffset.UTC));
    }

    if (value instanceof Enum) {
      return value.toString();
    }

    throw new InvalidContextException("the context's " + key + " is not a string, number, boolean or date-time");
  }

  private static @Nullable Instant instant(Object value) {
    if (value instanceof Instant) return (Instant) value;
    if (value instanceof Date) return ((Date) value).toInstant();
    if (value instanceof OffsetDateTime) return ((OffsetDateTime) value).toInstant();
    if (value instanceof ZonedDateTime) return ((ZonedDateTime) value).toInstant();
    if (value instanceof TemporalAccessor) {
      try {
        return Instant.from((TemporalAccessor) value);
      } catch (Exception e) {
        return null; // e.g. a LocalDateTime: not a point in time
      }
    }
    return null;
  }

  /** As JavaScript's String(n): no fraction on a whole number, NaN, Infinity, and an exponent below 1e-6 or from 1e21. */
  static @NotNull String number(@NotNull Number n) {
    if (n instanceof Integer || n instanceof Long || n instanceof Short || n instanceof Byte || n instanceof BigInteger) {
      return n.toString();
    }

    final double d = n.doubleValue();

    if (Double.isNaN(d)) return "NaN";
    if (Double.isInfinite(d)) return d > 0 ? "Infinity" : "-Infinity";
    if (d == 0) return "0";

    // the shortest decimal that reads back as the same double, as JavaScript chooses it
    final BigDecimal shortest = n instanceof BigDecimal ? ((BigDecimal) n).stripTrailingZeros()
      : new BigDecimal(Double.toString(d)).stripTrailingZeros();
    final double abs = Math.abs(d);

    if (abs >= 1e-6 && abs < 1e21) {
      return shortest.toPlainString();
    }

    final String digits = shortest.unscaledValue().abs().toString();
    final int exponent = digits.length() - 1 - shortest.scale();
    final String mantissa = digits.length() == 1 ? digits : digits.charAt(0) + "." + digits.substring(1);

    return (d < 0 ? "-" : "") + mantissa + "e" + (exponent >= 0 ? "+" : "-") + Math.abs(exponent);
  }
}
