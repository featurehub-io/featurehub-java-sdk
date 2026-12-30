package io.featurehub.client;

import java.time.Duration;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The environment variables every server-side FeatureHub SDK reads its configuration from
 * (featurehub-protocol.yaml providers.environment_variables), so the same deployment settings work whichever SDK an
 * application uses. Configuration given in code always wins, setting by setting.
 *
 * A variable counts as set when it is present and not empty after trimming. Durations use one strict grammar (a
 * number and a lowercase unit, ms, s, m or h, or 0), the same in every SDK.
 */
public final class FeatureHubEnvironment {
  private static final Logger log = LoggerFactory.getLogger(FeatureHubEnvironment.class);

  public static final String EDGE_URL = "FEATUREHUB_EDGE_URL";
  public static final String CLIENT_API_KEY = "FEATUREHUB_CLIENT_API_KEY";
  public static final String SERVER_API_KEY = "FEATUREHUB_SERVER_API_KEY";
  public static final String CONNECT_TYPE = "FEATUREHUB_CONNECT_TYPE";
  public static final String CONNECT_INTERVAL = "FEATUREHUB_CONNECT_INTERVAL";
  public static final String POLLING_REQ_TIMEOUT = "FEATUREHUB_POLLING_REQ_TIMEOUT";
  public static final String SSE_CONNECT_TIMEOUT = "FEATUREHUB_SSE_CONNECT_TIMEOUT";
  public static final String SSE_READ_TIMEOUT = "FEATUREHUB_SSE_READ_TIMEOUT";
  public static final String SSE_INITIAL_RETRY_DELAY = "FEATUREHUB_SSE_INITIAL_RETRY_DELAY";
  public static final String SSE_MAX_RETRY_DELAY = "FEATUREHUB_SSE_MAX_RETRY_DELAY";
  public static final String SSE_BACKOFF_MULTIPLIER = "FEATUREHUB_SSE_BACKOFF_MULTIPLIER";
  // for test processes only, never production, and deliberately not documented for applications
  // (featurehub-protocol.yaml polling_transport.interval.test_mode)
  static final String TEST_POLLING = "FEATUREHUB_TEST_POLLING";

  /**
   * Any poll interval other than 0 must be at least this (polling_transport.interval.minimum).
   */
  public static final Duration MINIMUM_POLL_INTERVAL = Duration.ofSeconds(5);

  private static final Pattern DURATION = Pattern.compile("^(0|([0-9]+(\\.[0-9]+)?)(ms|s|m|h))$");
  private static final Pattern MULTIPLIER = Pattern.compile("^[0-9]+(\\.[0-9]+)?$");

  private static volatile Function<String, String> source = System::getenv;
  // read once, when first asked
  private static volatile Boolean testPolling;

  /**
   * The modes FEATUREHUB_CONNECT_TYPE can choose.
   */
  public enum ConnectType {
    ACTIVE, PASSIVE, STREAMING
  }

  private FeatureHubEnvironment() {
  }

  /**
   * For tests: where variables are read from. Null restores the process environment.
   */
  static void setSource(@Nullable Function<String, String> newSource) {
    source = newSource == null ? System::getenv : newSource;
    testPolling = null;
  }

  /**
   * @return the variable's value, trimmed, or null if it is absent or empty
   */
  public static @Nullable String get(@NotNull String name) {
    final String value = source.apply(name);

    if (value == null || value.trim().isEmpty()) {
      return null;
    }

    return value.trim();
  }

  /**
   * Parses a duration by the specification's grammar: a decimal number with an optional fraction and a lowercase
   * unit (ms, s, m or h), or 0. "30" (no unit), "1m30s", "-30s" and "30S" are not durations.
   *
   * @throws FeatureHubValidationException if it is not a duration
   */
  public static @NotNull Duration parseDuration(@NotNull String name, @NotNull String value) {
    final Matcher m = DURATION.matcher(value.trim());

    if (!m.matches()) {
      throw new FeatureHubValidationException(String.format(
        "%s=%s is not a duration: use a number and a unit (ms, s, m or h), e.g. 30s, or 0", name, value));
    }

    if ("0".equals(m.group(1))) {
      return Duration.ZERO;
    }

    final double amount = Double.parseDouble(m.group(2));
    final double ms;

    switch (m.group(4)) {
      case "ms":
        ms = amount;
        break;
      case "s":
        ms = amount * 1000;
        break;
      case "m":
        ms = amount * 60_000;
        break;
      default:
        ms = amount * 3_600_000;
        break;
    }

    return Duration.ofNanos(Math.round(ms * 1_000_000));
  }

  /**
   * @return the duration variable, or null if it is not set
   * @throws FeatureHubValidationException if it is set but is not a duration
   */
  public static @Nullable Duration duration(@NotNull String name) {
    final String value = get(name);
    return value == null ? null : parseDuration(name, value);
  }

  /**
   * A duration variable other than FEATUREHUB_CONNECT_INTERVAL: one that is not a duration is logged and its default
   * used (providers.environment_variables.durations.invalid_values).
   */
  public static @Nullable Duration durationOrWarn(@NotNull String name) {
    try {
      return duration(name);
    } catch (FeatureHubValidationException e) {
      log.warn("[featurehub-sdk] {}, using the default", e.getMessage());
      return null;
    }
  }

  /**
   * How long one polling request may take, in milliseconds (0 is no limit): FEATUREHUB_POLLING_REQ_TIMEOUT, or the
   * default if it is not set or can't be read.
   */
  public static int pollingRequestTimeoutMs(@NotNull Duration defaultTimeout) {
    final Duration timeout = durationOrWarn(POLLING_REQ_TIMEOUT);
    return intMillis(timeout == null ? defaultTimeout : timeout);
  }

  /**
   * @return the duration in milliseconds, or the longest an int can hold (24 days) if it is longer
   */
  public static int intMillis(@NotNull Duration duration) {
    return (int) Math.min(Integer.MAX_VALUE, duration.toMillis());
  }

  /**
   * FEATUREHUB_SSE_BACKOFF_MULTIPLIER: a number (not a duration), at least 1. Logged and ignored otherwise.
   */
  public static @Nullable Double backoffMultiplier() {
    final String value = get(SSE_BACKOFF_MULTIPLIER);

    if (value == null) {
      return null;
    }

    if (!MULTIPLIER.matcher(value).matches() || Double.parseDouble(value) < 1) {
      log.warn("[featurehub-sdk] {}={} is not a number of at least 1, using the default", SSE_BACKOFF_MULTIPLIER, value);
      return null;
    }

    return Double.parseDouble(value);
  }

  /**
   * @return FEATUREHUB_CONNECT_TYPE, or null if it is not set
   * @throws FeatureHubValidationException if it is not active, passive or streaming (in any case)
   */
  public static @Nullable ConnectType connectType() {
    final String value = get(CONNECT_TYPE);

    if (value == null) {
      return null;
    }

    switch (value.toLowerCase(Locale.ROOT)) {
      case "active":
        return ConnectType.ACTIVE;
      case "passive":
        return ConnectType.PASSIVE;
      case "streaming":
        return ConnectType.STREAMING;
      default:
        throw new FeatureHubValidationException(String.format("%s=%s must be active, passive or streaming",
          CONNECT_TYPE, value));
    }
  }

  /**
   * @return FEATUREHUB_CONNECT_INTERVAL, or null if it is not set
   * @throws FeatureHubValidationException if it is not a duration, or is between 0 and 5 seconds (outside test mode)
   */
  public static @Nullable Duration connectInterval() {
    final Duration interval = duration(CONNECT_INTERVAL);

    if (interval != null) {
      validatePollInterval(CONNECT_INTERVAL, interval);
    }

    return interval;
  }

  /**
   * A poll interval is 0 (poll once and stop) or at least 5 seconds; in test mode anything above 0. Never negative.
   *
   * @throws FeatureHubValidationException if it is not
   */
  public static void validatePollInterval(@NotNull String what, @NotNull Duration interval) {
    if (interval.isNegative()) {
      throw new FeatureHubValidationException(String.format("%s of %s is negative", what, interval));
    }

    if (!interval.isZero() && interval.compareTo(MINIMUM_POLL_INTERVAL) < 0 && !testPolling()) {
      throw new FeatureHubValidationException(String.format(
        "%s of %dms is too short: a poll interval is 0 (poll once) or at least 5 seconds", what, interval.toMillis()));
    }
  }

  /**
   * Test mode (FEATUREHUB_TEST_POLLING=true), for test processes only: any poll interval above 0 is allowed, and a
   * FeatureHub pollInterval of at least 1 second is used. Read once.
   */
  public static boolean testPolling() {
    Boolean on = testPolling;

    if (on == null) {
      final String value = get(TEST_POLLING);
      on = value != null && "true".equalsIgnoreCase(value);
      testPolling = on;

      if (on) {
        log.warn("[featurehub-sdk] {} is on: the 5 second minimum poll interval is off. This is for tests only.",
          TEST_POLLING);
      }
    }

    return on;
  }

  /**
   * @return the smallest pollInterval FeatureHub may ask for, in seconds: 5, or 1 in test mode
   */
  public static int minimumServerPollIntervalSeconds() {
    return testPolling() ? 1 : 5;
  }
}
