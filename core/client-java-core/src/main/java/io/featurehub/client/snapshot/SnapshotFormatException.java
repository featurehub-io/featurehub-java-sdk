package io.featurehub.client.snapshot;

/** A snapshot that can't be read (feature-snapshot-protocol.yaml encoding.feature_snapshot.decoding). */
public class SnapshotFormatException extends RuntimeException {
  public SnapshotFormatException(String message) {
    super(message);
  }

  public SnapshotFormatException(String message, Throwable cause) {
    super(message, cause);
  }
}
