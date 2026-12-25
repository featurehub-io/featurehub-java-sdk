package io.featurehub.client;

/**
 * A server evaluated key is for one user. A context with another user key, or one that signs the user in or out, is
 * refused: close this configuration and create a new one for the other user
 * (featurehub-protocol.yaml providers.context_change.single_context.one_user_enforced).
 */
public class AnotherUserException extends RuntimeException {
  public AnotherUserException() {
    super("[featurehub-sdk] a server evaluated key is for one user: this context has another user key (or signs the " +
      "user in or out), so it was refused. Close this configuration and create a new one for the other user.");
  }
}
