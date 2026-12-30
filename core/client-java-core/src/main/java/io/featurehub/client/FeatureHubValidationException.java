package io.featurehub.client;

/**
 * The configuration is not valid (featurehub-protocol.yaml providers.validation_errors): for example a poll interval
 * between 0 and 5 seconds, a malformed duration in an environment variable, or an unknown FEATUREHUB_CONNECT_TYPE.
 */
public class FeatureHubValidationException extends IllegalArgumentException {
  public FeatureHubValidationException(String message) {
    super(message);
  }
}
