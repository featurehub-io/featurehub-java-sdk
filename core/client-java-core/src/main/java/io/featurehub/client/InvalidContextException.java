package io.featurehub.client;

/**
 * An evaluation context that can't be used (featurehub-protocol.yaml encoding.evaluation_context): a value that is an
 * object, or a list holding one. A snapshot server answers it with 400.
 */
public class InvalidContextException extends IllegalArgumentException {
  public InvalidContextException(String message) {
    super(message);
  }
}
