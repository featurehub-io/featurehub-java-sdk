package io.featurehub.client.jersey

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.edge.EdgeRetryService
import io.featurehub.client.edge.EdgeRetryer
import org.glassfish.jersey.media.sse.SseFeature
import spock.lang.Specification

import jakarta.ws.rs.client.Client
import jakarta.ws.rs.client.ClientBuilder
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientRequestFilter
import jakarta.ws.rs.client.WebTarget
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * featurehub-protocol.yaml conformance client-default-headers: a JAX-RS Client given to the SDK, with a filter that
 * adds x-featurehub, If-None-Match and Last-Event-ID to every request, has none of them sent, polling or streaming. The
 * SDK's own are sent when it has them (featurehub_edge.extra_headers.client_defaults). Checked against a real local
 * server.
 */
class ClientDefaultHeadersSpec extends Specification {
  static final String SERVER_KEY = 'default/a1b2c3d4-0000-4000-8000-000000000001/ling'
  static final String CLIENT_KEY = 'default/a1b2c3d4-0000-4000-8000-000000000001/ling*kwong'
  static final String FEATURES = '[{"id":"a1b2c3d4-0000-4000-8000-0000000000f1","key":"kwong_pastry","version":1,' +
    '"type":"BOOLEAN","value":true,"l":false}]'

  // a client's default headers, none of which may reach Edge
  static final Map<String, String> DEFAULTS = ['x-featurehub': 'plan=keep-silent', 'If-None-Match': '"always-wonder"',
                                               'Last-Event-ID': 'juad']

  ServerSocket server
  // each request's headers, names in lower case
  List<Map<String, String>> requests = new CopyOnWriteArrayList<>()
  EdgeFeatureHubConfig config
  def edge
  List<Client> clients = []

  def setup() {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    Thread.start('client-default-headers') {
      try {
        while (true) {
          def socket = server.accept()
          Thread.start { answer(socket) }
        }
      } catch (Exception ignored) {}
    }
  }

  def cleanup() {
    edge?.close()
    config?.close()
    clients*.close()
    server?.close()
  }

  void answer(Socket socket) {
    try {
      def reader = new BufferedReader(new InputStreamReader(socket.inputStream, 'ISO-8859-1'))
      def target = reader.readLine().split(' ')[1]
      def headers = [:]
      String line
      while ((line = reader.readLine()) != null && !line.isEmpty()) {
        def colon = line.indexOf(':')
        def name = line.substring(0, colon).trim().toLowerCase()
        // a header sent twice would be seen here as two values
        headers[name] = headers.containsKey(name) ? headers[name] + ' | ' + line.substring(colon + 1).trim() :
          line.substring(colon + 1).trim()
      }
      requests << headers
      def out = socket.outputStream
      if (target.startsWith('/features/')) {
        // one event, then the stream ends, so the client connects again with its id
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n" +
          "event: features\nid: 7\ndata: ${FEATURES}\n\n").getBytes('UTF-8'))
      } else {
        def body = "[{\"id\":\"a1b2c3d4-0000-4000-8000-000000000001\",\"features\":${FEATURES}}]".getBytes('UTF-8')
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nETag: \"kwong-1\"\r\n" +
          "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n").getBytes('UTF-8'))
        out.write(body)
      }
      out.flush()
    } catch (Exception ignored) {
    } finally {
      socket.close()
    }
  }

  static class Defaults implements ClientRequestFilter {
    @Override
    void filter(ClientRequestContext request) {
      DEFAULTS.each { k, v -> request.headers.putSingle(k, v) }
    }
  }

  // the application's own client, with its default headers, at the usual priority or a high one
  Client client(Integer priority) {
    def builder = ClientBuilder.newBuilder().register(SseFeature)
    def client = priority == null ? builder.register(new Defaults()).build() :
      builder.register(new Defaults(), priority).build()
    clients << client
    client
  }

  EdgeFeatureHubConfig config(String key) {
    config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", key)
    config
  }

  RestClient polling(String key, Integer priority) {
    edge = new RestClient(null, new FeatureServiceImpl(client(priority)), config(key),
      EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().rest().build(), 0)
    edge
  }

  static class DefaultsSSEClient extends JerseySSEClient {
    final Client own

    DefaultsSSEClient(EdgeFeatureHubConfig config, EdgeRetryService retryer, Client own) {
      super(null, config, retryer)
      this.own = own
    }

    @Override
    protected WebTarget makeEventSourceTarget(Client client, String sdkUrl) {
      return own.target(URI.create(sdkUrl))
    }
  }

  def "client-default-headers: polling with a server evaluated key sends the SDK's context and ETag, never the client's (priority #priority)"() {
    given:
      def client = polling(SERVER_KEY, priority)
    when:
      client.contextChange('plan=free,userkey=ling', '0').get(5, TimeUnit.SECONDS)
      client.poll().get(5, TimeUnit.SECONDS)
    then:
      requests.size() == 2
      requests[0]['x-featurehub'] == 'plan=free,userkey=ling'
      !requests[0].containsKey('if-none-match')
      !requests[0].containsKey('last-event-id')
      requests[1]['x-featurehub'] == 'plan=free,userkey=ling'
      requests[1]['if-none-match'] == '"kwong-1"'
      !requests[1].containsKey('last-event-id')
    where:
      priority << [null, Integer.MAX_VALUE - 1]
  }

  def "client-default-headers: polling with a client evaluated key sends no context, and only the SDK's ETag (priority #priority)"() {
    given:
      def client = polling(CLIENT_KEY, priority)
    when:
      client.contextChange(null, '0').get(5, TimeUnit.SECONDS)
      client.poll().get(5, TimeUnit.SECONDS)
    then:
      requests.size() == 2
      requests.every { !it.containsKey('x-featurehub') && !it.containsKey('last-event-id') }
      !requests[0].containsKey('if-none-match')
      requests[1]['if-none-match'] == '"kwong-1"'
    where:
      priority << [null, Integer.MAX_VALUE - 1]
  }

  def "client-default-headers: streaming sends the SDK's context and Last-Event-ID, never the client's (priority #priority)"() {
    given:
      edge = new DefaultsSSEClient(config(SERVER_KEY), EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build(),
        client(priority))
    when: "it connects, has an event with id 7, and the stream ends"
      edge.contextChange('plan=free,userkey=ling', '0').get(5, TimeUnit.SECONDS)
      def deadline = System.currentTimeMillis() + 20_000
      while (requests.size() < 2 && System.currentTimeMillis() < deadline) { Thread.sleep(50) }
    then: "the reconnection has the SDK's event id"
      requests.size() >= 2
      requests.every { it['x-featurehub'] == 'plan=free,userkey=ling' && !it.containsKey('if-none-match') }
      !requests[0].containsKey('last-event-id')
      requests[1]['last-event-id'] == '7'
    where:
      priority << [null, Integer.MAX_VALUE - 1]
  }
}
