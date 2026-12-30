package io.featurehub.okhttp

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.Readiness
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Closing while the stream is quiet: Edge has sent the features and then nothing, with the connection open. close()
 * returns promptly, the thread reading the stream ends, and Edge sees the connection drop.
 */
class QuietCloseSpec extends Specification {
  ServerSocket server
  Socket accepted
  CompletableFuture<Long> dropped = new CompletableFuture<>()
  CountDownLatch connected = new CountDownLatch(1)
  CountDownLatch requested = new CountDownLatch(1)
  // counted down to send the response headers: held back to close before they arrive
  CountDownLatch sendHeaders = new CountDownLatch(0)
  AtomicInteger connections = new AtomicInteger()
  EdgeFeatureHubConfig config

  def setup() {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    Thread.start('quiet-edge') {
      try {
        accepted = server.accept()
        connections.incrementAndGet()
        def input = accepted.inputStream
        def reader = new BufferedReader(new InputStreamReader(input, 'ISO-8859-1'))
        String line
        while ((line = reader.readLine()) != null && !line.isEmpty()) {}
        requested.countDown()
        sendHeaders.await(10, TimeUnit.SECONDS)
        def out = accepted.outputStream
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n\r\n" +
          "event: features\ndata: [{\"id\":\"${UUID.randomUUID()}\",\"key\":\"ling\",\"version\":1,\"type\":\"BOOLEAN\"," +
          "\"value\":true,\"l\":false}]\n\n").getBytes('UTF-8'))
        out.flush()
        connected.countDown()
        // then silence: wait for the client to drop the connection
        while (input.read() >= 0) {}
        dropped.complete(System.nanoTime())
      } catch (Exception ignored) {
        dropped.complete(System.nanoTime())
      }
      // count any connection made after that
      try {
        while (true) { server.accept(); connections.incrementAndGet() }
      } catch (Exception ignored) {}
    }
    config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", "${UUID.randomUUID()}/ling*orm")
    config.streaming()
  }

  def cleanup() {
    accepted?.close()
    server?.close()
  }

  void connectAndReceive() {
    config.init(5, TimeUnit.SECONDS)
    assert connected.await(5, TimeUnit.SECONDS)
    def deadline = System.currentTimeMillis() + 5000
    while (config.repository.readiness != Readiness.Ready && System.currentTimeMillis() < deadline) { Thread.sleep(20) }
    assert config.repository.readiness == Readiness.Ready
    Thread.sleep(200) // nothing more comes: the client is blocked reading
  }

  static boolean reading() {
    Thread.getAllStackTraces().any { t, stack ->
      t.alive && stack.any { it.className.contains("okhttp3.internal.sse") || it.className.contains("ServerSentEventReader") }
    }
  }

  static boolean noReaderWithin(long ms) {
    def deadline = System.currentTimeMillis() + ms
    while (reading() && System.currentTimeMillis() < deadline) { Thread.sleep(20) }
    !reading()
  }

  def "closing from the application's thread while the stream is quiet returns promptly, and the connection drops"() {
    given:
      connectAndReceive()
      assert reading()
    when:
      def start = System.nanoTime()
      config.close()
      def took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
      def droppedAt = dropped.get(5, TimeUnit.SECONDS)
    then:
      took < 2000
      TimeUnit.NANOSECONDS.toMillis(droppedAt - start) < 5000
      noReaderWithin(3000)
  }

  def "closing from a feature listener while the stream is quiet returns promptly, and the connection drops"() {
    given:
      def closedIn = new CompletableFuture<Long>()
      def start = 0L
      config.repository.getFeat('ling').addListener({ fs ->
        if (fs.flag) {
          start = System.nanoTime()
          config.close()
          closedIn.complete(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start))
        }
      } as io.featurehub.client.FeatureListener)
    when:
      config.init(5, TimeUnit.SECONDS)
      def took = closedIn.get(10, TimeUnit.SECONDS)
      def droppedAt = dropped.get(5, TimeUnit.SECONDS)
    then:
      took < 2000
      TimeUnit.NANOSECONDS.toMillis(droppedAt - start) < 5000
      noReaderWithin(3000)
  }

  def "closed after the request is sent but before the response headers, the connection it then gets is closed, and no other is made"() {
    given:
      sendHeaders = new CountDownLatch(1)
      Thread.start { try { config.init(5, TimeUnit.SECONDS) } catch (Exception ignored) {} }
      assert requested.await(5, TimeUnit.SECONDS)
    when:
      def start = System.nanoTime()
      config.close()
      def took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
      sendHeaders.countDown()
      def droppedAt = dropped.get(5, TimeUnit.SECONDS)
      Thread.sleep(1500) // long enough for a retry
    then:
      took < 2000
      TimeUnit.NANOSECONDS.toMillis(droppedAt - start) < 5000
      connections.get() == 1
      noReaderWithin(3000)
  }
}
