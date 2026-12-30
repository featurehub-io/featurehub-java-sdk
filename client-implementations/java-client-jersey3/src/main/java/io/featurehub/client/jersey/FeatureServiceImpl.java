package io.featurehub.client.jersey;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.net.URI;
import java.util.Map;
import org.jetbrains.annotations.NotNull;

public class FeatureServiceImpl implements FeatureService {
  private final Client client;

  public FeatureServiceImpl(@NotNull Client client) {
    this.client = client;
  }

  private Invocation.Builder request(@NotNull String url, @NotNull Map<String, String> headers) {
    final Invocation.Builder builder = ProtocolHeadersFilter.last(client.target(URI.create(url))).request();
    headers.forEach(builder::header);
    // the Client may be the application's, with default headers of its own
    return ProtocolHeadersFilter.mark(builder, headers);
  }

  @Override
  public @NotNull EdgeResponse get(@NotNull String url, @NotNull Map<String, String> headers) {
    return read(request(url, headers).get());
  }

  @Override
  public @NotNull EdgeResponse put(@NotNull String url, @NotNull String json, @NotNull Map<String, String> headers) {
    return read(request(url, headers).put(Entity.entity(json, MediaType.APPLICATION_JSON_TYPE)));
  }

  /**
   * Closes the JAX-RS client, with its connections and threads.
   */
  @Override
  public void close() {
    client.close();
  }

  private static EdgeResponse read(Response response) {
    try {
      final String body = response.hasEntity() ? response.readEntity(String.class) : null;
      return new EdgeResponse(response.getStatus(), response.getHeaderString("etag"),
        response.getHeaderString("Retry-After"), body);
    } finally {
      response.close();
    }
  }
}
