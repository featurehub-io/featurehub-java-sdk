package io.featurehub.client.jersey;

import io.featurehub.client.edge.EdgeRequest;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The last request filter on the SDK's requests to Edge. A Client given to the SDK (or a target from
 * makeEventSourceTarget) may have a filter of its own that adds x-featurehub, If-None-Match or Last-Event-ID to every
 * request: this removes them, and sets the ones the SDK is sending on this request, so the context, ETag and event id
 * are always the SDK's own (featurehub-protocol.yaml featurehub_edge.extra_headers.client_defaults). A request the SDK
 * did not mark is left as it is.
 */
final class ProtocolHeadersFilter implements ClientRequestFilter {
  static final String PROPERTY = "io.featurehub.sdk.protocol-headers";

  /**
   * The target, with this filter run after every other.
   */
  static @NotNull WebTarget last(@NotNull WebTarget target) {
    if (!target.getConfiguration().isRegistered(ProtocolHeadersFilter.class)) {
      target.register(new ProtocolHeadersFilter(), Integer.MAX_VALUE);
    }

    return target;
  }

  /**
   * Marks the request with the headers the SDK is sending on it.
   */
  static @NotNull Invocation.Builder mark(@NotNull Invocation.Builder request, @NotNull Map<String, String> headers) {
    return request.property(PROPERTY, EdgeRequest.protocolHeaders(headers));
  }

  @Override
  @SuppressWarnings("unchecked")
  public void filter(ClientRequestContext request) {
    final Object sent = request.getProperty(PROPERTY);

    if (!(sent instanceof Map)) {
      return;
    }

    final MultivaluedMap<String, Object> headers = request.getHeaders();
    final List<String> protocol = new ArrayList<>();

    for (String name : headers.keySet()) {
      if (EdgeRequest.isProtocolHeader(name)) {
        protocol.add(name);
      }
    }

    protocol.forEach(headers::remove);
    ((Map<String, String>) sent).forEach(headers::putSingle);
  }
}
