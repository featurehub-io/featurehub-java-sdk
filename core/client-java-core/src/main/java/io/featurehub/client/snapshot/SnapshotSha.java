package io.featurehub.client.snapshot;

import io.featurehub.client.FeatureSetSha;
import io.featurehub.sse.model.FeatureState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * A snapshot's sha (feature-snapshot-protocol.yaml encoding.snapshot_sha), and so its ETag: the features' ids and
 * versions, the snapshot's form ({@code sendContext=true} evaluated, {@code sendContext=false} served as delivered)
 * and the x-featurehub header of the context it was evaluated for. So a snapshot for one context never has the sha
 * of another's, and the two forms of the same features never share one. It is never the features' own SHA
 * ({@link FeatureSetSha}).
 */
public final class SnapshotSha {
  private SnapshotSha() {
  }

  /** The input of {@link FeatureSetSha}: "&lt;id&gt;:&lt;version&gt;" sorted by id, joined with "|". */
  public static @NotNull String featuresInput(@NotNull Collection<FeatureState> features) {
    final List<String> ids = new ArrayList<>(features.size());

    for (FeatureState f : features) {
      ids.add(f.getId() + ":" + (f.getVersion() == null ? 0L : f.getVersion()));
    }

    ids.sort((a, b) -> a.substring(0, a.lastIndexOf(':')).compareTo(b.substring(0, b.lastIndexOf(':'))));
    return String.join("|", ids);
  }

  /**
   * @param featuresInput {@link #featuresInput} of the features
   * @param sendContext   true for an evaluated snapshot, false for one served as delivered
   * @param header        the context's x-featurehub header; null for no context, an empty one, or the as-delivered
   *                      form
   */
  public static @NotNull String sha(@NotNull String featuresInput, boolean sendContext, @Nullable String header) {
    String input = featuresInput + "|sendContext=" + sendContext;

    if (sendContext && header != null && !header.isEmpty()) {
      input += "|" + header;
    }

    return sha256(input);
  }

  /** The ETag of a snapshot with this sha: the sha in double quotes (encoding.etag). */
  public static @NotNull String etag(@NotNull String sha) {
    return "\"" + sha + "\"";
  }

  static @NotNull String sha256(@NotNull String input) {
    try {
      final byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
      final StringBuilder hex = new StringBuilder(hash.length * 2);

      for (byte b : hash) {
        hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
      }

      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e);
    }
  }
}
