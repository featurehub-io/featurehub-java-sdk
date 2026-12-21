package io.featurehub.client;

import io.featurehub.sse.model.FeatureState;
import org.jetbrains.annotations.NotNull;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The SHA of a set of features (featurehub-protocol.yaml encoding.sha): it identifies the set by its features' ids and
 * versions only, never their values. The Redis store keeps it beside the features it shares, and the snapshot
 * protocol uses it as a snapshot's sha and ETag, so every component (and every SDK, in any language) computes it the
 * same way:
 *
 * <ol>
 *   <li>sort the features by id, as plain strings</li>
 *   <li>map each to {@code <id>:<version>}, the version as a base-10 integer (a missing one is 0)</li>
 *   <li>join them with {@code |}</li>
 *   <li>SHA-256 of the UTF-8 bytes, as 64 lowercase hex characters</li>
 * </ol>
 */
public final class FeatureSetSha {
  private FeatureSetSha() {
  }

  public static @NotNull String sha(@NotNull Collection<FeatureState> features) {
    final List<String> parts = new ArrayList<>(features.size());

    for (FeatureState feature : features) {
      parts.add(feature.getId() + ":" + (feature.getVersion() == null ? 0L : feature.getVersion()));
    }

    // sorting "<id>:<version>" by the id alone: compare up to the ':' (ids never contain one)
    parts.sort((a, b) -> a.substring(0, a.lastIndexOf(':')).compareTo(b.substring(0, b.lastIndexOf(':'))));

    return sha256(String.join("|", parts));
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
