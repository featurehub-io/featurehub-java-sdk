package io.featurehub.okhttp

import io.featurehub.client.ClientContext
import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.Readiness
import spock.lang.Specification

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * featurehub-protocol.yaml conformance direct-context-change, streaming: with a server evaluated key and the SDK used
 * directly, build() for a new context doesn't finish before that context's features arrive. Meanwhile readiness is
 * Stale and a read gives the value from before the change. A server that never answers ends the wait at its limit,
 * and features that arrive later are used.
 */
class ServerEvalStreamingChangeSpec extends Specification {
  ServerSocket server
  List<Socket> sockets = new CopyOnWriteArrayList<>()
  // how long to hold back each user's response, in ms
  Map<String, Long> delays = new ConcurrentHashMap<>()
  // users whose request is answered with this status, and no stream
  Map<String, Integer> statuses = new ConcurrentHashMap<>()
  EdgeFeatureHubConfig config

  def setup() {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    Thread.start('server-eval-edge') {
      try {
        while (true) {
          def socket = server.accept()
          sockets << socket
          Thread.start { answer(socket) }
        }
      } catch (Exception ignored) {}
    }
    config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}",
      'default/a1b2c3d4-0000-4000-8000-000000000001/ling')
    config.streaming()
  }

  void answer(Socket socket) {
    try {
      def input = socket.inputStream
      def reader = new BufferedReader(new InputStreamReader(input, 'ISO-8859-1'))
      String user = 'nobody'
      String line
      while ((line = reader.readLine()) != null && !line.isEmpty()) {
        if (line.toLowerCase().startsWith('x-featurehub:')) {
          user = URLDecoder.decode(line.substring('x-featurehub:'.length()).trim(), 'UTF-8').replace('userkey=', '')
        }
      }
      Thread.sleep(delays.getOrDefault(user, 0L))
      def out = socket.outputStream
      if (statuses.containsKey(user)) {
        out.write("HTTP/1.1 ${statuses[user]} Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes('UTF-8'))
        out.flush()
        return
      }
      out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n\r\n" +
        "event: features\nid: 1\ndata: [{\"id\":\"a1b2c3d4-0000-4000-8000-0000000000f1\",\"key\":\"whose\"," +
        "\"version\":1,\"type\":\"STRING\",\"value\":\"$user\",\"l\":false}]\n\n").getBytes('UTF-8'))
      out.flush()
      // then quiet, until the client drops it
      while (input.read() >= 0) {}
    } catch (Exception ignored) {
    } finally {
      socket.close()
    }
  }

  def cleanup() {
    config?.close()
    server?.close()
    sockets.each { it.close() }
  }

  ClientContext lingIsReady() {
    def ctx = config.newContext().userKey('ling').build().get(5, TimeUnit.SECONDS)
    assert ctx.feature('whose').string == 'ling'
    assert config.readiness == Readiness.Ready
    ctx
  }

  def "direct-context-change: build() for a new context doesn't finish before its features arrive, and meanwhile a read gives the earlier value, Stale"() {
    given:
      def ctx = lingIsReady()
      delays['orm'] = 1500L
    when:
      def start = System.currentTimeMillis()
      def building = ctx.userKey('orm').build()
      Thread.sleep(400)
    then: "it waits, and until then the earlier context's value is read, marked Stale"
      !building.done
      config.readiness == Readiness.Stale
      ctx.feature('whose').string == 'ling'
    when:
      building.get(5, TimeUnit.SECONDS)
    then: "it finishes once the new context's features are held"
      System.currentTimeMillis() - start >= 1400
      ctx.feature('whose').string == 'orm'
      config.readiness == Readiness.Ready
  }

  def "direct-context-change: with a server that doesn't answer, build() finishes at its limit, and features that arrive later are used"() {
    given:
      def ctx = lingIsReady()
      delays['kornaphat'] = 12_000L
    when:
      def start = System.currentTimeMillis()
      ctx.userKey('kornaphat').build().get(20, TimeUnit.SECONDS)
      def took = System.currentTimeMillis() - start
    then: "the limit is 10 seconds"
      took >= 9_500
      took < 11_500
      config.readiness == Readiness.Stale
      ctx.feature('whose').string == 'ling'
    when: "the features arrive later"
      def deadline = System.currentTimeMillis() + 5000
      while (ctx.feature('whose').string != 'kornaphat' && System.currentTimeMillis() < deadline) { Thread.sleep(50) }
    then:
      ctx.feature('whose').string == 'kornaphat'
      config.readiness == Readiness.Ready
  }

  def "direct-context-change-overtaken: streaming, a change overtaken by another waits for the newest one's features"() {
    given:
      def ctx = lingIsReady()
      delays['kornaphat'] = 1000L
      delays['orm'] = 1500L
    when: "kornaphat is asked for, then orm before kornaphat's answer"
      def first = ctx.userKey('kornaphat').build()
      Thread.sleep(200)
      def second = ctx.userKey('orm').build()
      Thread.sleep(1100) // kornaphat's answer would have come
    then: "neither has finished"
      !first.done
      !second.done
    when:
      first.get(5, TimeUnit.SECONDS)
      second.get(5, TimeUnit.SECONDS)
    then: "both finish once orm's features are held"
      ctx.feature('whose').string == 'orm'
      config.readiness == Readiness.Ready
  }

  def "direct-context-change-overtaken: streaming, a change whose request failed and is waiting to be retried waits for the newer change's features"() {
    given:
      def ctx = lingIsReady()
      statuses['kornaphat'] = 503
      delays['orm'] = 800L
    when: "kornaphat's request fails, and is to be retried"
      def first = ctx.userKey('kornaphat').build()
      Thread.sleep(500)
    then:
      !first.done
    when: "orm replaces it, and the retry it was waiting for"
      def second = ctx.userKey('orm').build()
      Thread.sleep(300)
    then:
      !first.done
    when:
      first.get(5, TimeUnit.SECONDS)
      second.get(5, TimeUnit.SECONDS)
    then: "both finish once orm's features are held"
      ctx.feature('whose').string == 'orm'
      config.readiness == Readiness.Ready
  }
}
