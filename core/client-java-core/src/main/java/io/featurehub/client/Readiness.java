package io.featurehub.client;

/**
 * The repository's readiness (featurehub-protocol.yaml repository.readiness).
 */
public enum Readiness {
  /**
   * No features are held.
   */
  NotReady,
  /**
   * Features are held and are current (for the current context, from a live source).
   */
  Ready,
  /**
   * Features are held and keep being evaluated, but may not be current: a server evaluated context change is in
   * progress, or the connection has stopped for good after features arrived (see
   * {@link FeatureRepository#isConnectionFailed()} and {@link FeatureRepository#isEnvironmentStale()}, which tell
   * the two apart).
   */
  Stale,
  /**
   * The connection failed before any features were received. Final for that connection: one made in its place (after
   * closeEdge()) takes it back to NotReady.
   */
  Failed;

  public boolean isReady() {
    return this == Ready;
  }
}
