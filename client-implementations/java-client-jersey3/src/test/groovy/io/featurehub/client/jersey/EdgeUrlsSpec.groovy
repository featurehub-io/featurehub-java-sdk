package io.featurehub.client.jersey

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.Readiness
import io.featurehub.sse.model.FeatureStateUpdate
import spock.lang.Specification

import java.util.concurrent.CopyOnWriteArrayList
import spock.lang.Shared
import spock.lang.Unroll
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
  // as polling sends them: / as %2F, * as it is (featurehub_edge.query_parameters.api_key_encoding)
  static final String LING_KEY_QUERY = "default%2F${LING_ENV}%2Fling*kwong"
  static final String ORM_KEY_QUERY = "default%2F${ORM_ENV}%2Form*kornaphat"
  // the host's query, sent exactly as given, less the parameters named like the SDK's
  static final String HOST_QUERY = 'tenant=a%20b&z=1&a=2'

  // featurehub-sdk-docs specs/fixtures/request_urls.json, copied unchanged (conformance request-urls.fixture)
  @Shared Map fixture = new com.fasterxml.jackson.databind.ObjectMapper()
    .readValue(EdgeUrlsSpec.getResourceAsStream('/request_urls.json'), Map)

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
      keys == ["apiKey=${LING_KEY_QUERY}", "apiKey=${ORM_KEY_QUERY}"]*.toString()
      config.readiness == Readiness.Ready
      config.repository.getFeat('ling').flag
      config.repository.getFeat('orm').flag
  }

  def "api_key_encoding: polling sends the key's / as %2F and its * as it is"() {
    given:
      config = new EdgeFeatureHubConfig(host(), LING_KEY)
      config.restPassive(180)
    when:
      config.init(5, TimeUnit.SECONDS)
    then:
      firstRequest('GET').target.contains("apiKey=default%2F${LING_ENV}%2Fling*kwong&")
  }

  def "request-urls (#edge), polling with two keys: the host's query first, as given, then the keys and the SDK's own parameters once"() {
    given:
      config = new EdgeFeatureHubConfig(host() + edge, [LING_KEY, ORM_KEY])
      config.restPassive(180)
    when:
      config.init(5, TimeUnit.SECONDS)
    then:
      firstRequest('GET').target ==
        "/edge/features?${HOST_QUERY}&apiKey=${LING_KEY_QUERY}&apiKey=${ORM_KEY_QUERY}&contextSha=0&sdk_version=2".toString()
      config.repository.getFeat('ling').flag
      config.repository.getFeat('orm').flag
    where:
      edge << ['/edge/?tenant=a%20b&z=1&a=2&sdk_version=1', '/edge?tenant=a%20b&z=1&a=2&sdk_version=1',
               '/edge/?tenant=a%20b&apiKey=x&z=1&contextSha=x&a=2&xfeaturehub=y']
  }

  def "request-urls (#edge), streaming: the key as it is in the path, then the host's query as given, and the SDK's own parameters once"() {
    given:
      config = new EdgeFeatureHubConfig(host() + edge, LING_KEY)
      config.streaming()
    when:
      config.init()
    then:
      firstRequest('GET').target == "/edge/features/${LING_KEY}?${HOST_QUERY}&contextSha=0&sdk_version=2".toString()
    where:
      edge << ['/edge/?tenant=a%20b&z=1&a=2&sdk_version=1', '/edge?tenant=a%20b&z=1&a=2&sdk_version=1']
  }

  def "request-urls (#edge), the feature updater: the host's query as given, less the SDK's parameters, the feature key as one path segment, and the extra headers"() {
    given:
      config = new EdgeFeatureHubConfig(host() + edge, LING_KEY)
      config.header('x-tenant', 'omuco')
      def updater = new TestSDKClient(config)
    when:
      def result = updater.updateFeature('ling orm/คอง?#', new FeatureStateUpdate().lock(false))
      def put = firstRequest('PUT')
    then:
      result.code == 200
      put.target == "/edge/features/${LING_KEY}/ling%20orm%2F%E0%B8%84%E0%B8%AD%E0%B8%87%3F%23?${HOST_QUERY}".toString()
      put.headers['x-tenant'] == 'omuco'
    cleanup:
      updater?.close()
    where:
      edge << ['/edge/?tenant=a%20b&z=1&a=2&sdk_version=1', '/edge?tenant=a%20b&z=1&a=2&sdk_version=1']
  }

  def "request-urls.escapes: a host query's escapes are sent byte for byte when #how"() {
    given:
      config = new EdgeFeatureHubConfig(host() + '/edge/?t=%7e%7E%41%2d%e0+x%20&flag&t=2', LING_KEY)
      def updater = null
    when:
      if (how == 'polling') {
        config.restPassive(180)
        config.init(5, TimeUnit.SECONDS)
      } else if (how == 'streaming') {
        config.streaming()
        config.init()
      } else {
        updater = new TestSDKClient(config)
        updater.updateFeature('ling', new FeatureStateUpdate().lock(false))
      }
      def target = firstRequest(how == 'updating' ? 'PUT' : 'GET').target
    then:
      target.substring(target.indexOf('?') + 1).startsWith('t=%7e%7E%41%2d%e0+x%20&flag&t=2')
    cleanup:
      updater?.close()
    where:
      how << ['polling', 'streaming', 'updating']
  }

  def "request-urls.path-escapes: the escapes in the host's path are sent byte for byte when #how"() {
    given:
      config = new EdgeFeatureHubConfig(host() + '/a%7eb%7E%2d', LING_KEY)
      def updater = null
    when:
      if (how == 'polling') {
        config.restPassive(180)
        config.init(5, TimeUnit.SECONDS)
      } else if (how == 'streaming') {
        config.streaming()
        config.init()
      } else {
        updater = new TestSDKClient(config)
        updater.updateFeature('ling', new FeatureStateUpdate().lock(false))
      }
      def target = firstRequest(how == 'updating' ? 'PUT' : 'GET').target
    then:
      target.startsWith('/a%7eb%7E%2d/features')
    cleanup:
      updater?.close()
    where:
      how << ['polling', 'streaming', 'updating']
  }

  static final String FIXTURE_EDGE = 'https://edge.example.com'
  static final String FIXTURE_SNAPSHOT = 'https://my.app'

  // the entries whose bytes an HTTP client might rewrite: a host query or a context
  List<Map> edgeEntries() {
    fixture.edge.findAll { (it.host.contains('?') || it.context) && it.host.startsWith(FIXTURE_EDGE) }
  }

  void buildFor(Map entry) {
    if (entry.context && !io.featurehub.client.FeatureHubConfig.sdkKeyIsClientSideEvaluated(entry.api_keys)) {
      def ctx = config.newContext()
      entry.context.each { name, values -> ctx.attrs(name as String, values as List<String>) }
      try { ctx.build().get(15, TimeUnit.SECONDS) } catch (Exception ignored) {}
    } else {
      try { config.init(5, TimeUnit.SECONDS) } catch (Exception ignored) {}
    }
  }

  List<String> sent(String method, String expected) {
    def deadline = System.currentTimeMillis() + 5000
    while (System.currentTimeMillis() < deadline && !requests.any { it.method == method && it.target == expected }) {
      Thread.sleep(20)
    }
    requests.findAll { it.method == method }*.target
  }

  @Unroll
  def "request-urls.fixture, sent as built (#mode): #entry.name"() {
    given:
      requests.clear()
      def expected = entry[mode].substring(FIXTURE_EDGE.length())
      config = new EdgeFeatureHubConfig(host() + entry.host.substring(FIXTURE_EDGE.length()), entry.api_keys)
      def updater = null
    when:
      if (mode == 'poll') {
        config.restPassive(180)
        buildFor(entry)
      } else if (mode == 'stream') {
        config.streaming()
        buildFor(entry)
      } else {
        updater = new TestSDKClient(config)
        updater.setFeatureState(entry.api_keys[0] as String, entry.feature_key as String, new FeatureStateUpdate().lock(false))
      }
      def targets = sent(mode == 'update' ? 'PUT' : 'GET', expected)
    then:
      targets.contains(expected)
    cleanup:
      updater?.close()
    where:
      [entry, mode] << [edgeEntries(), ['poll', 'stream', 'update']].combinations().findAll { e, m -> e[m] != null }
  }

  @Unroll
  def "request-urls.fixture, snapshot sent as built: #entry.name"() {
    given:
      requests.clear()
      def expected = entry.request.substring(FIXTURE_SNAPSHOT.length())
      config = EdgeFeatureHubConfig.forFeaturesUrl(host() + entry.url.substring(FIXTURE_SNAPSHOT.length()), true)
      config.restActive(java.time.Duration.ofSeconds(60))
    when:
      def ctx = config.newContext()
      entry.context.each { name, values -> ctx.attrs(name as String, values as List<String>) }
      try { ctx.build().get(15, TimeUnit.SECONDS) } catch (Exception ignored) {}
      def targets = sent('GET', expected)
    then:
      targets.contains(expected)
    where:
      entry << fixture.snapshot
  }
}
