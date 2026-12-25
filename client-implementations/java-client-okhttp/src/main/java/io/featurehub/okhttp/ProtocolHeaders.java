package io.featurehub.okhttp;

import io.featurehub.client.edge.EdgeRequest;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.Map;

/**
 * The last network interceptor on the SDK's OKHttp clients. An OKHttpClient made by a subclass may add x-featurehub,
 * If-None-Match or Last-Event-ID to every request (an interceptor setting default headers, say): this removes them,
 * and sets the ones the SDK is sending on this request, so the context, ETag and event id are always the SDK's own
 * (featurehub-protocol.yaml featurehub_edge.extra_headers.client_defaults). A request the SDK did not mark is left as
 * it is.
 */
final class ProtocolHeaders implements Interceptor {
  /**
   * The SDK's protocol headers for one request, carried as the request's tag, which interceptors keep.
   */
  static final class Sent {
    @NotNull final Map<String, String> headers;

    Sent(@NotNull Map<String, String> headers) {
      this.headers = EdgeRequest.protocolHeaders(headers);
    }
  }

  /**
   * Marks the request with the headers the SDK is sending on it.
   */
  static @NotNull Request.Builder mark(@NotNull Request.Builder builder, @NotNull Map<String, String> headers) {
    return builder.tag(Sent.class, new Sent(headers));
  }

  /**
   * The client, with this as its last network interceptor.
   */
  static @NotNull OkHttpClient last(@NotNull OkHttpClient client) {
    return client.newBuilder().addNetworkInterceptor(new ProtocolHeaders()).build();
  }

  @Override
  public @NotNull Response intercept(@NotNull Chain chain) throws IOException {
    final Request request = chain.request();
    final Sent sent = request.tag(Sent.class);

    if (sent == null) {
      return chain.proceed(request);
    }

    final Request.Builder builder = request.newBuilder();

    for (String name : request.headers().names()) {
      if (EdgeRequest.isProtocolHeader(name)) {
        builder.removeHeader(name);
      }
    }

    sent.headers.forEach(builder::header);

    return chain.proceed(builder.build());
  }
}
