package io.featurehub.client;

/**
 * The repository's connection events (featurehub-protocol.yaml repository.connection_events): the only reliable
 * signal that the source of its features has stopped for good. Each is told once for a connection, when it first
 * happens, and only if it is still true when a listener's turn comes; a listener added later is told at once. A
 * connection made in place of a stopped one (after closeEdge()) starts afresh, and can have events of its own.
 */
public enum ConnectionEvent {
  /**
   * The connection updating the repository has permanently failed (e.g. the API key was rejected) and will send
   * nothing more. Before any features readiness is {@link Readiness#Failed}, after them {@link Readiness#Stale}, and
   * the last features keep being evaluated.
   */
  ConnectionFailed,
  /**
   * FeatureHub says the environment is stale and will send no further updates (a 236 when polling, edge.stale when
   * streaming). The last features keep being evaluated.
   */
  EnvironmentStale
}
