package io.featurehub.client.jersey;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.edge.BlockingStreamEdgeService;
import io.featurehub.client.edge.EdgeRequest;
import io.featurehub.client.edge.EdgeRetryService;
import io.featurehub.client.edge.StreamingConnectionTracker;
import io.featurehub.client.utils.SdkVersion;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.client.ResponseProcessingException;
import jakarta.ws.rs.client.WebTarget;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.client.ClientProperties;
import org.glassfish.jersey.jackson.JacksonFeature;
import org.glassfish.jersey.media.sse.EventInput;
import org.glassfish.jersey.media.sse.InboundEvent;
import org.glassfish.jersey.media.sse.SseFeature;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Connects with Jersey's EventInput. The connection handling is all in BlockingStreamEdgeService.
 */
public class JerseySSEClient extends BlockingStreamEdgeService {
  private static final Logger log = LoggerFactory.getLogger(JerseySSEClient.class);
  private static final String SDK = "Java-Jersey3";
  private final Client client;
  private Consumer<EventInput> notify;
  // the connection this thread is making, for makeEventSource()
  private final ThreadLocal<StreamingConnectionTracker.Connection<Stream>> connecting = new ThreadLocal<>();
  // or, when asked by openStream(header, lastEventId), its context and last event id
  private final ThreadLocal<String[]> connectingWith = new ThreadLocal<>();

  public JerseySSEClient(@Nullable InternalFeatureRepository repository, @NotNull FeatureHubConfig config,
                         @NotNull EdgeRetryService retryer) {
    super(repository, config, retryer);

    client = ClientBuilder.newBuilder()
      .register(JacksonFeature.class)
      .register(SseFeature.class)
      .register(new EventStreamFilter()).build();

    client.property(ClientProperties.CONNECT_TIMEOUT, retryer.getServerConnectTimeoutMs());
    client.property(ClientProperties.READ_TIMEOUT, retryer.getServerReadTimeoutMs());

    log.trace("client set connect timeout to {} and read timeout to {}", retryer.getServerConnectTimeoutMs(), retryer.getServerReadTimeoutMs());
  }

  /**
   * A 200 with no Content-Type is the stream, so Jersey is told it is one; one with another type (e.g. a gateway's
   * HTML page) is a failed connection, temporary like a network error
   * (featurehub-protocol.yaml streaming.connection_errors.not_an_event_stream).
   */
  static final class EventStreamFilter implements ClientResponseFilter {
    @Override
    public void filter(ClientRequestContext request, ClientResponseContext response) throws IOException {
      if (response.getStatus() != 200) {
        return;
      }

      final String type = response.getHeaderString("Content-Type");

      if (type == null || type.trim().isEmpty()) {
        response.getHeaders().putSingle("Content-Type", SseFeature.SERVER_SENT_EVENTS);
      } else if (!MediaType.valueOf(type).isCompatible(SseFeature.SERVER_SENT_EVENTS_TYPE)) {
        // not the type itself: a server's Content-Type can repeat the URL (featurehub_edge.request_url.in_logs)
        throw new IOException("FeatureHub Edge did not answer with an event stream");
      }
    }
  }

  @NotNull
  protected WebTarget makeEventSourceTarget(Client client, String sdkUrl) {
    // a URI, so nothing in it is read as a template
    return client.target(java.net.URI.create(sdkUrl));
  }

  /**
   * Makes the connection.
   *
   * @param header - the x-featurehub header (context) to connect with, if any
   * @param lastEventId - the last event id received for this context, if any
   */
  protected EventInput makeEventSource(@Nullable String header, @Nullable String lastEventId) {
    final StreamingConnectionTracker.Connection<Stream> connection = connecting.get();
    final String url = connection == null ? EdgeRequest.streamingUrl(config, "0") : streamingUrl(connection);
    // last, so a filter on the target's client can't replace the protocol headers
    Invocation.Builder request = ProtocolHeadersFilter.last(makeEventSourceTarget(client, url)).request();
    final Map<String, String> headers;

    if (connection != null) {
      headers = streamingHeaders(connection, SdkVersion.sdkVersionHeader(SDK));
    } else {
      headers = new java.util.LinkedHashMap<>();

      if (header != null) {
        headers.put("x-featurehub", header);
      }

      if (lastEventId != null) {
        headers.put("Last-Event-ID", lastEventId);
      }

      headers.put("X-SDK", SdkVersion.sdkVersionHeader(SDK));
    }

    for (Map.Entry<String, String> h : headers.entrySet()) {
      request = request.header(h.getKey(), h.getValue());
    }

    request = ProtocolHeadersFilter.mark(request, headers);

    log.trace("[featurehub-sdk] connecting to {}", SafeLog.url(url));

    return request.get(EventInput.class);
  }

  /**
   * Makes the connection for the context and last event id being connected with.
   *
   * @deprecated override {@link #makeEventSource(String, String)} instead. This is still called, so existing
   * overrides keep working, and by default calls it.
   */
  @Deprecated
  protected EventInput makeEventSource() {
    final StreamingConnectionTracker.Connection<Stream> connection = connecting.get();

    if (connection != null) {
      return makeEventSource(connection.getHeader(), connection.getLastEventId());
    }

    final String[] with = connectingWith.get();
    return makeEventSource(with == null ? null : with[0], with == null ? null : with[1]);
  }

  @Override
  protected @NotNull Stream openStream(@NotNull StreamingConnectionTracker.Connection<Stream> connection) {
    connecting.set(connection);

    try {
      return new EventInputStream(makeEventSource());
    } finally {
      connecting.remove();
    }
  }

  @Override
  protected @NotNull Stream openStream(@Nullable String header, @Nullable String lastEventId) {
    connectingWith.set(new String[] {header, lastEventId});

    try {
      return new EventInputStream(makeEventSource());
    } finally {
      connectingWith.remove();
    }
  }

  @Override
  protected int statusOf(@NotNull Throwable failure) {
    // both carry the response Edge answered with, e.g. a 404 whose body Jersey couldn't read is a
    // ResponseProcessingException rather than a NotFoundException
    final Response response = failure instanceof WebApplicationException
      ? ((WebApplicationException) failure).getResponse()
      : failure instanceof ResponseProcessingException ? ((ResponseProcessingException) failure).getResponse() : null;
    return response == null ? 0 : response.getStatus();
  }

  @Override
  protected void beforeRead() {
    if (notify != null) { // this is for testing
      notify.accept(null);
    }
  }

  @Override
  protected void closeLibrary() {
    // like the connection, closing the client can block while it is being read, so do it in the background
    runInBackground(() -> {
      try {
        client.close();
      } catch (Exception e) {
        log.trace("[featurehub-sdk] failed to close client: {}", SafeLog.error(e));
      }
    });
  }

  public void setNotify(Consumer<EventInput> notify) {
    this.notify = notify;
  }

  private static final class EventInputStream implements Stream {
    private final EventInput input;

    EventInputStream(EventInput input) {
      this.input = input;
    }

    @Override
    public boolean isClosed() {
      return input.isClosed();
    }

    @Override
    public @Nullable Event read() {
      final InboundEvent event = input.read();
      return event == null ? null : new Event(event.getName(), event.getId(), event.readData());
    }

    @Override
    public void close() {
      input.close();
    }
  }
}
