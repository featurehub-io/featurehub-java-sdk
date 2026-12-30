package io.featurehub.client.edge;

import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.Readiness;
import io.featurehub.sse.model.SSEResultState;
import org.jetbrains.annotations.NotNull;

/**
 * How every client (SSE or REST) treats the HTTP status Edge answers with, and being told to stop.
 */
public final class EdgeStatus {
  private EdgeStatus() {
  }

  /**
   * @return true if the status means retrying will never change it, so we must permanently stop: every 4xx, 429
   * included (featurehub-protocol.yaml featurehub_edge: the key is rejected). Anything else (a 5xx, a 1xx or 3xx...)
   * may well go away.
   */
  public static boolean requestsArePointless(int status) {
    return status >= 400 && status < 500;
  }

  /**
   * @return true if Edge answered with a status that may go away: a 5xx, or a 1xx or 3xx, which isn't a valid answer.
   * Not a 2xx (that failed for another reason), nor 0 (there was no answer).
   */
  public static boolean isRetriedStatus(int status) {
    return status >= 100 && !requestsArePointless(status) && status / 100 != 2;
  }

  /**
   * @return true if the status means the api key doesn't exist
   */
  public static boolean isApiKeyNotFound(int status) {
    return status == 400 || status == 404;
  }

  /**
   * @return true if the status means we aren't allowed in
   */
  public static boolean isNotPermitted(int status) {
    return status == 401 || status == 403;
  }

  /**
   * We will never get features (e.g. the api key doesn't exist). Features we already have are still served, so only
   * if we never had any have we failed.
   *
   * @param source - where the failure came from, e.g. "streaming" or "polling"
   */
  public static void failIfNeverReady(@NotNull InternalFeatureRepository repository, @NotNull String source) {
    if (repository.getReadiness() == Readiness.NotReady) {
      repository.notify(SSEResultState.FAILURE, source);
    }
  }
}
