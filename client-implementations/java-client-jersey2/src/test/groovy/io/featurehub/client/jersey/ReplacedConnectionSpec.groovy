package io.featurehub.client.jersey

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.Readiness
import spock.lang.Specification
import spock.lang.Unroll

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * featurehub-protocol.yaml conformance replaced-connection, against a real local server: ling's connection is closed
 * while its first request is in flight, and the config makes another, in the other mode, for the same context. What
 * the first one brings afterwards, newer features, a 403 or a 236, is not used. A server evaluated key is for one
 * user, and it is ling's throughout.
 */
class ReplacedConnectionSpec extends Specification {
  static final String KEY = 'default/a1b2c3d4-0000-4000-8000-000000000001/ling'

  ServerSocket server
  List<Socket> sockets = new CopyOnWriteArrayList<>()
  AtomicInteger received = new AtomicInteger()
  // the first request is held back for firstDelay ms and answered with firstStatus, or features at version 5
  long firstDelay
  Integer firstStatus
  long laterDelay
  volatile boolean firstAnswered
  EdgeFeatureHubConfig config

  def setup() {
    server = new ServerSocket(0, 100, InetAddress.getLoopbackAddress())
    Thread.start('replaced-connection-edge') {
      try {
        while (true) {
          def socket = server.accept()
          sockets << socket
          Thread.start { answer(socket) }
        }
      } catch (Exception ignored) {}
    }
  }

  def cleanup() {
    config?.close()
    server?.close()
    sockets.each { it.close() }
  }

  void answer(Socket socket) {
    def first = false
    try {
      def input = socket.inputStream
      def reader = new BufferedReader(new InputStreamReader(input, 'ISO-8859-1'))
      def target = reader.readLine().split(' ')[1]
      String line
      while ((line = reader.readLine()) != null && !line.isEmpty()) {}
      first = received.getAndIncrement() == 0
      Thread.sleep(first ? firstDelay : laterDelay)
      def out = socket.outputStream
      def value = first ? 'kwong-pastry' : 'char-siu'
      def features = "[{\"id\":\"a1b2c3d4-0000-4000-8000-0000000000f1\",\"key\":\"juad\",\"version\":${first ? 5 : 1}," +
        "\"type\":\"STRING\",\"value\":\"$value\",\"l\":false}]"
      if (first && firstStatus == 403) {
        out.write("HTTP/1.1 403 Rejected\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes('UTF-8'))
      } else if (target.startsWith('/features/')) {
        def event = first && firstStatus == 236 ? "event: config\ndata: {\"edge.stale\": true}\n\n" : ''
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n\r\n" +
          "event: features\nid: 1\ndata: ${features}\n\n${event}").getBytes('UTF-8'))
        out.flush()
        firstAnswered |= first
        while (input.read() >= 0) {}
      } else {
        def body = "[{\"id\":\"a1b2c3d4-0000-4000-8000-000000000001\",\"features\":${features}}]".getBytes('UTF-8')
        def status = first && firstStatus == 236 ? '236 Stale' : '200 OK'
        out.write(("HTTP/1.1 ${status}\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n" +
          "Connection: close\r\n\r\n").getBytes('UTF-8'))
        out.write(body)
      }
      out.flush()
    } catch (Exception ignored) {
    } finally {
      firstAnswered |= first
      socket.close()
    }
  }

  static void mode(EdgeFeatureHubConfig config, String transport) {
    transport == 'polling' ? config.restPassive(180) : config.streaming()
  }

  @Unroll
  def "replaced-connection: #first closed in flight and replaced by #second, its #answer answered #when, is not used"() {
    given: "ling's first connection is asking for the paid plan's features"
      firstStatus = answer == 'newer set' ? null : (answer == '403' ? 403 : 236)
      firstDelay = when == 'first' ? 600 : 2000
      laterDelay = when == 'first' ? 1500 : 0
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      mode(config, first)
      def ctx = config.newContext().userKey('ling').attr('plan', 'paid')
      ctx.build()
      def deadline = System.currentTimeMillis() + 5000
      while (received.get() == 0 && System.currentTimeMillis() < deadline) { Thread.sleep(10) }
    when: "the application closes it, and the config makes another in the other mode"
      config.closeEdge()
      mode(config, second)
      def again = config.newContext().build().get(15, TimeUnit.SECONDS)
      deadline = System.currentTimeMillis() + 5000
      while (!firstAnswered && System.currentTimeMillis() < deadline) { Thread.sleep(10) }
      Thread.sleep(500) // anything the first one brought has been handled
    then: "the new connection's features are held, and nothing failed or went stale"
      received.get() >= 2
      again.feature('juad').string == 'char-siu'
      config.readiness == Readiness.Ready
      !config.connectionFailed
      !config.environmentStale
    where:
      [first, second, answer, when] << [
        [['polling', 'streaming'], ['streaming', 'polling']],
        ['newer set', '403', '236'],
        ['first', 'after the new one']
      ].combinations().collect { it.flatten() }
  }
}
