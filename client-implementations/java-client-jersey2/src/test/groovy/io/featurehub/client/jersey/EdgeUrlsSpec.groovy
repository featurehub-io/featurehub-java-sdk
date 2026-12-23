package io.featurehub.client.jersey

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.Readiness
import io.featurehub.sse.model.FeatureStateUpdate
import spock.lang.Specification

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The URLs and headers this client sends, checked against a real local HTTP server: several API keys when polling
 * (featurehub_edge.polling), an edge URL that carries a query (featurehub_edge.query_parameters.host_query) for polling,
 * streaming and the feature updater (featurehub_edge.feature_updates), and how the API key is written.
 */
class EdgeUrlsSpec extends Specification {
  static final String LING_ENV = 'a1b2c3d4-0000-4000-8000-00000000000a'
  static final String ORM_ENV = 'a1b2c3d4-0000-4000-8000-00000000000b'
  static final String LING_KEY = "default/${LING_ENV}/ling*kwong"
  static final String ORM_KEY = "default/${ORM_ENV}/orm*kornaphat"

  ServerSocket server
  // each request: its request line target, its headers (names in lower case) and its body
  List<Map> requests = new CopyOnWriteArrayList<>()
  EdgeFeatureHubConfig config

  def setup() {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    Thread.start('edge-urls') {
      try {
        while (true) {
          def socket = server.accept()
          Thread.start { answer(socket) }
        }
      } catch (Exception ignored) {}
    }
  }

  def cleanup() {
    config?.close()
    server?.close()
  }

  static String feature(String id, String key) {
    "{\"id\":\"$id\",\"key\":\"$key\",\"version\":1,\"type\":\"BOOLEAN\",\"value\":true,\"l\":false}"
  }

  void answer(Socket socket) {
    try {
      def input = new DataInputStream(socket.inputStream)
      def line = readLine(input)
      def target = line.split(' ')[1]
      def method = line.split(' ')[0]
      def headers = [:]
      String h
      while ((h = readLine(input)) != null && !h.isEmpty()) {
        def colon = h.indexOf(':')
        headers[h.substring(0, colon).trim().toLowerCase()] = h.substring(colon + 1).trim()
      }
      def length = (headers['content-length'] ?: '0') as int
      def body = new byte[length]
      input.readFully(body)
      requests << [method: method, target: target, headers: headers, body: new String(body, 'UTF-8')]

      def out = socket.outputStream
      if (method == 'PUT') {
        out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes('UTF-8'))
      } else if (target.contains('/features/')) {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n" +
          "event: features\nid: 1\ndata: [${feature('a1b2c3d4-0000-4000-8000-0000000000f1', 'ling')}]\n\n").getBytes('UTF-8'))
        out.flush()
        Thread.sleep(500)
      } else {
        def json = "[{\"id\":\"$LING_ENV\",\"features\":[${feature('a1b2c3d4-0000-4000-8000-0000000000f1', 'ling')}]}," +
          "{\"id\":\"$ORM_ENV\",\"features\":[${feature('a1b2c3d4-0000-4000-8000-0000000000f2', 'orm')}]}]"
        def bytes = json.getBytes('UTF-8')
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.length}\r\n" +
          "Connection: close\r\n\r\n").getBytes('UTF-8'))
        out.write(bytes)
      }
      out.flush()
    } catch (Exception ignored) {
    } finally {
      socket.close()
    }
  }

  static String readLine(DataInputStream input) {
    def buf = new ByteArrayOutputStream()
    int c
    while ((c = input.read()) >= 0) {
      if (c == '\n' as char) break
      if (c != '\r' as char) buf.write(c)
    }
    c < 0 && buf.size() == 0 ? null : buf.toString('UTF-8')
  }

  String host() { "http://127.0.0.1:${server.localPort}" }

  Map firstRequest(String method) {
    def deadline = System.currentTimeMillis() + 5000
    while (System.currentTimeMillis() < deadline) {
      def found = requests.find { it.method == method }
      if (found) return found
      Thread.sleep(20)
    }
    null
  }

  def "several API keys, polling: the server gets every key, in order, and the features of every environment are held"() {
    given:
      config = new EdgeFeatureHubConfig(host(), [LING_KEY, ORM_KEY])
      config.restPassive(180)
    when:
      config.init(5, TimeUnit.SECONDS)
      def target = firstRequest('GET').target
      def keys = target.substring(target.indexOf('?') + 1).split('&').findAll { it.startsWith('apiKey=') }
    then:
      keys == ["apiKey=${LING_KEY}", "apiKey=${ORM_KEY}"]*.toString()
      config.readiness == Readiness.Ready
      config.repository.getFeat('ling').flag
      config.repository.getFeat('orm').flag
  }

  def "the API key is sent as it is: its / and * are not encoded"() {
    given:
      config = new EdgeFeatureHubConfig(host(), LING_KEY)
      config.restPassive(180)
    when:
      config.init(5, TimeUnit.SECONDS)
    then:
      firstRequest('GET').target.contains("apiKey=default/${LING_ENV}/ling*kwong&")
  }

  def "an edge URL with a query (#edge), polling: the path goes before the query, the host's query comes first, and the SDK's own parameters appear once"() {
    given:
      config = new EdgeFeatureHubConfig(host() + edge, LING_KEY)
      config.restPassive(180)
    when:
      config.init(5, TimeUnit.SECONDS)
    then:
      firstRequest('GET').target == "/edge/features?tenant=omuco&apiKey=${LING_KEY}&contextSha=0&sdk_version=2".toString()
    where:
      edge << ['/edge/?tenant=omuco', '/edge?tenant=omuco', '/edge/?tenant=omuco&sdk_version=1&contextSha=x']
  }

  def "an edge URL with a query (#edge), streaming: the path goes before the query, the host's query comes first, and the SDK's own parameters appear once"() {
    given:
      config = new EdgeFeatureHubConfig(host() + edge, LING_KEY)
      config.streaming()
    when:
      config.init()
    then:
      firstRequest('GET').target == "/edge/features/${LING_KEY}?tenant=omuco&contextSha=0&sdk_version=2".toString()
    where:
      edge << ['/edge/?tenant=omuco', '/edge?tenant=omuco', '/edge/?tenant=omuco&sdk_version=1&contextSha=x']
  }

  def "an edge URL with a query (#edge), the feature updater: the query is kept, the feature key is one path segment, and the extra headers are sent"() {
    given:
      config = new EdgeFeatureHubConfig(host() + edge, LING_KEY)
      config.header('x-tenant', 'omuco')
      def updater = new TestSDKClient(config)
    when:
      def result = updater.updateFeature('ling orm/คอง?#', new FeatureStateUpdate().lock(false))
      def put = firstRequest('PUT')
    then:
      result.code == 200
      put.target == "/edge/features/${LING_KEY}/ling%20orm%2F%E0%B8%84%E0%B8%AD%E0%B8%87%3F%23?tenant=omuco".toString()
      put.headers['x-tenant'] == 'omuco'
    cleanup:
      updater?.close()
    where:
      edge << ['/edge/?tenant=omuco', '/edge?tenant=omuco']
  }
}
