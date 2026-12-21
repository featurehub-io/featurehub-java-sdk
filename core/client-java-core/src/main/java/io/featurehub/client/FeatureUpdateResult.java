package io.featurehub.client;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * What came of a feature update (featurehub-protocol.yaml featurehub_edge.feature_updates.responses): the outcome
 * Edge answered, never an exception. A network error or timeout is FAILED with no status (a code of 0).
 */
public class FeatureUpdateResult extends TestApiResult {
  public enum Outcome {
    /** 200 or 201: accepted and published, it reaches the clients later */
    APPLIED,
    /** 202: neither the value nor the lock would change */
    UNCHANGED,
    /** 400: nothing to do, or a value not valid for the feature's type */
    INVALID,
    /** 403: the key's service account lacks the permission the change needs */
    FORBIDDEN,
    /** 404: the API key, the environment or the feature does not exist */
    NOT_FOUND,
    /** 412: changing a locked feature's value without unlocking it, or clearing a flag's value */
    NOT_POSSIBLE,
    /** 503: updates are blocked for now; see {@link #getRetryAfter()} */
    UNAVAILABLE,
    /** any other status, a network error or a timeout */
    FAILED
  }

  @NotNull private final Outcome outcome;
  @Nullable private final Duration retryAfter;

  public FeatureUpdateResult(int code, @NotNull Outcome outcome, @Nullable Duration retryAfter) {
    super(code);
    this.outcome = outcome;
    this.retryAfter = retryAfter;
  }

  /**
   * @param status - the HTTP status Edge answered
   * @param retryAfterHeader - its Retry-After header, if any: seconds, or an HTTP date
   */
  public static @NotNull FeatureUpdateResult fromStatus(int status, @Nullable String retryAfterHeader) {
    switch (status) {
      case 200:
      case 201:
        return new FeatureUpdateResult(status, Outcome.APPLIED, null);
      case 202:
        return new FeatureUpdateResult(status, Outcome.UNCHANGED, null);
      case 400:
        return new FeatureUpdateResult(status, Outcome.INVALID, null);
      case 403:
        return new FeatureUpdateResult(status, Outcome.FORBIDDEN, null);
      case 404:
        return new FeatureUpdateResult(status, Outcome.NOT_FOUND, null);
      case 412:
        return new FeatureUpdateResult(status, Outcome.NOT_POSSIBLE, null);
      case 503:
        return new FeatureUpdateResult(status, Outcome.UNAVAILABLE, parseRetryAfter(retryAfterHeader));
      default:
        return new FeatureUpdateResult(status, Outcome.FAILED, null);
    }
  }

  /**
   * The request never got an answer (a network error or a timeout).
   */
  public static @NotNull FeatureUpdateResult networkFailure() {
    return new FeatureUpdateResult(0, Outcome.FAILED, null);
  }

  static @Nullable Duration parseRetryAfter(@Nullable String header) {
    if (header == null || header.trim().isEmpty()) {
      return null;
    }

    final String value = header.trim();

    try {
      return Duration.ofSeconds(Math.max(0, Long.parseLong(value)));
    } catch (NumberFormatException ignored) {
      // an HTTP date instead
    }

    try {
      final Duration until = Duration.between(ZonedDateTime.now(),
        ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME));
      return until.isNegative() ? Duration.ZERO : until;
    } catch (Exception e) {
      return null;
    }
  }

  public @NotNull Outcome getOutcome() {
    return outcome;
  }

  /**
   * @return how long to wait before trying again, when Edge said (a 503's Retry-After)
   */
  public @Nullable Duration getRetryAfter() {
    return retryAfter;
  }

  /**
   * @return the HTTP status, or null for a network error or timeout
   */
  public @Nullable Integer getStatus() {
    return getCode() == 0 ? null : getCode();
  }

  @Override
  public boolean isSuccess() {
    return outcome == Outcome.APPLIED || outcome == Outcome.UNCHANGED;
  }

  @Override
  public boolean isFailed() {
    return !isSuccess();
  }

  @Override
  public String toString() {
    return "FeatureUpdateResult{" + outcome + (getStatus() == null ? "" : ", " + getStatus()) +
      (retryAfter == null ? "" : ", retryAfter=" + retryAfter) + "}";
  }
}
