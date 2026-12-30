package io.featurehub.client.snapshot;

/**
 * The snapshot store has no features yet, or refused to attach (a server-evaluated key): a snapshot server answers
 * 503 (feature-snapshot-protocol.yaml server.snapshot_store.ready).
 */
public class SnapshotNotReadyException extends RuntimeException {
  public SnapshotNotReadyException(String message) {
    super(message);
  }
}
