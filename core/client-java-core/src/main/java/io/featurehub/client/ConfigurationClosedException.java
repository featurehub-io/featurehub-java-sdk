package io.featurehub.client;

/**
 * Thrown when an operation is attempted on a {@link FeatureHubConfig} that has already been closed. A closed config is
 * never started again: create a new one (featurehub-protocol.yaml providers.initialisation.after_shutdown). With a
 * server evaluated key that is the only way to serve another user.
 */
public class ConfigurationClosedException extends RuntimeException {
  public ConfigurationClosedException() {
    super("[featurehub-sdk] this FeatureHubConfig has been closed and cannot be started again: create a new one");
  }
}
