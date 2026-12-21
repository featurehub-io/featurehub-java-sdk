package io.featurehub.client.jersey;

import java.util.Map;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * The HTTP requests the Jersey clients make to Edge. What they carry and what their answers mean is decided in core
 * (EdgePolling and FeatureUpdates), so this only moves bytes.
 */
public interface FeatureService {
  /**
   * An answer from Edge.
   */
  final class EdgeResponse {
    public final int status;
    @Nullable public final String etag;
    @Nullable public final String retryAfter;
    @Nullable public final String body;

    public EdgeResponse(int status, @Nullable String etag, @Nullable String retryAfter, @Nullable String body) {
      this.status = status;
      this.etag = etag;
      this.retryAfter = retryAfter;
      this.body = body;
    }
  }

  /**
   * GET the url with these headers
   */
  @NotNull EdgeResponse get(@NotNull String url, @NotNull Map<String, String> headers);

  /**
   * PUT this JSON to the url with these headers
   */
  @NotNull EdgeResponse put(@NotNull String url, @NotNull String json, @NotNull Map<String, String> headers);

  /**
   * Release what is used to make the requests. The Jersey clients call it, when they are closed, on a FeatureService
   * they made; one you gave them is yours to close.
   */
  default void close() {
  }
}
