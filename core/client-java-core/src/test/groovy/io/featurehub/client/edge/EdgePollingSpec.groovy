package io.featurehub.client.edge

import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.FeatureHubEnvironment
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.client.Readiness
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification
import spock.lang.Unroll

import java.time.Duration

/**
 * featurehub-protocol.yaml featurehub_edge.polling, independent of the HTTP library. Named after the conformance
 * checks where there is one.
 */
class EdgePollingSpec extends Specification {
  InternalFeatureRepository repo
  FeatureHubConfig config
  Map<String, String> extraHeaders
  String hostQuery
  boolean serverEvaluation
  List<String> apiKeys

  def setup() {
    extraHeaders = [:]
    hostQuery = null
    serverEvaluation = true
    apiKeys = ['ling/kwong']
    repo = Mock(InternalFeatureRepository)
    repo.applyForContext(*_) >> { a -> a[1].run(); true }
    repo.getJsonObjectMapper() >> new Jackson2ObjectMapper()
    config = Mock(FeatureHubConfig)
    config.baseUrl() >> 'http://edge.omu.co'
    config.baseUrlQuery() >> { hostQuery }
    config.apiKeys() >> { apiKeys }
    config.getExtraHeaders() >> { extraHeaders }
    config.isServerEvaluation() >> { serverEvaluation }
  }

  def cleanup() {
    FeatureHubEnvironment.setSource(null)
  }

  EdgePolling polling(Duration interval = Duration.ofSeconds(60)) {
    return new EdgePolling(repo, config, interval, 'Java-Test')
  }

  static String env(String name, String features = '[]', Integer pollInterval = null) {
    def id = name ==~ /[0-9a-f-]{36}/ ? name : UUID.nameUUIDFromBytes(name.bytes).toString()
    return """{"id": "${id}", "features": ${features}${pollInterval == null ? '' : ", \"pollInterval\": ${pollInterval}"}}"""
  }

  static String feature(String key, int version = 1) {
    return """{"id": "${UUID.nameUUIDFromBytes(key.bytes)}", "key": "${key}", "version": ${version}, "type": "BOOLEAN", "value": true}"""
  }

  def "the polling URL is apiKeys, then contextSha, then sdk_version=2"() {
    given:
      apiKeys = ['ling/kwong', 'orm/kornaphat']
    when:
      def req = polling().request()
    then:
      req.url == 'http://edge.omu.co/features?apiKey=ling%2Fkwong&apiKey=orm%2Fkornaphat&contextSha=0&sdk_version=2'
  }

  def "a query string on the host comes first, without any of the SDK's own parameters"() {
    given:
      hostQuery = 'tenant=isaan&sdk_version=1&contextSha=abc&apiKey=x'
    expect:
      polling().request().url == 'http://edge.omu.co/features?tenant=isaan&apiKey=ling%2Fkwong&contextSha=0&sdk_version=2'
  }

  def "extra-headers-precedence: extra headers are sent, but never the SDK's own protocol headers"() {
    given:
      extraHeaders = ['X-Gateway': 'chago', 'X-FeatureHub': 'fiona', 'if-none-match': 'tofu', 'LAST-EVENT-ID': 'uni']
      def p = polling()
    when: "there is no ETag and no context"
      def first = p.request()
    then:
      first.headers == ['X-Gateway': 'chago', 'X-SDK': 'Java-Test']
    when: "there is a context and an ETag"
      p.contextChange('plan=free,userkey=ling', 'sha1')
      p.response(p.request(), 200, '"etag-orm"', "[${env('e1')}]")
      def second = p.request()
    then:
      second.headers == ['X-Gateway': 'chago', 'x-featurehub': 'plan=free,userkey=ling', 'If-None-Match': '"etag-orm"', 'X-SDK': 'Java-Test']
  }

  def "edge-polling-several-environments: every environment's features arrive in one full set"() {
    given:
      def p = polling()
      def e1 = UUID.randomUUID()
      def e2 = UUID.randomUUID()
      List<FeatureState> notified
    when:
      p.response(p.request(), 200, null, "[${env(e1.toString(), "[${feature('ling')}]")}, null, ${env(e2.toString(), "[${feature('orm')}]")}]")
    then:
      1 * repo.updateFeatures(_, 'polling') >> { args -> notified = args[0] }
      notified*.key == ['ling', 'orm']
      notified*.environmentId == [e1, e2]
  }

  @Unroll
  def "edge-polling-invalid-body: #body is not FeatureHub's array of environments, so nothing is notified"() {
    given:
      def p = polling()
    when:
      p.response(p.request(), 200, '"etag-kwong"', body)
    then:
      0 * repo.updateFeatures(*_)
      0 * repo.notify(*_)
      !p.stopped
      p.etag == null
    where:
      body << ['{"id": "e1", "features": []}', '["e1"]', '[{"id": "e1", "features": {"key": "f1"}}]', 'keep silent', '', null, '17']
  }

  def "edge-polling-etag-per-context: a 304 keeps the ETag, and so do errors"() {
    given:
      def p = polling()
      p.response(p.request(), 200, '"etag-khon-kaen"', "[${env('e1')}]")
    when:
      p.response(p.request(), 304, null, null)
      p.response(p.request(), 503, null, null)
      p.failure(p.request(), new IOException('always wonder'))
    then:
      p.request().headers['If-None-Match'] == '"etag-khon-kaen"'
      0 * repo.notify(*_)
  }

  def "edge-polling-etag-per-context: a context change clears the ETag"() {
    given:
      def p = polling()
      p.response(p.request(), 200, '"etag-ling"', "[${env('e1')}]")
    when:
      p.contextChange('plan=paid,userkey=ling', 'sha-paid')
    then:
      !p.request().headers.containsKey('If-None-Match')
  }

  def "edge-polling-etag-per-context: an answer for a request whose context changed in flight is not kept"() {
    given:
      def p = polling()
      def inFlight = p.request()
    when:
      p.contextChange('plan=paid,userkey=ling', 'sha-paid')
      p.response(inFlight, 200, '"etag-old-context"', "[${env('e1', "[${feature('ling')}]")}]")
    then:
      p.etag == null
      0 * repo.updateFeatures(*_)
  }

  def "the same context again keeps the ETag"() {
    given:
      def p = polling()
      p.contextChange('plan=paid,userkey=ling', 'sha-paid')
      p.response(p.request(), 200, '"etag-orm"', "[${env('e1')}]")
    when:
      p.contextChange('plan=paid,userkey=ling', 'sha-paid')
    then:
      p.etag == '"etag-orm"'
  }

  def "edge-stale: a 236 applies the features, then the environment is stale and polling stops"() {
    given:
      def p = polling()
    when:
      p.response(p.request(), 236, null, "[${env('e1', "[${feature('juad')}]")}]")
    then:
      1 * repo.updateFeatures({ it*.key == ['juad'] }, 'polling')
    then:
      1 * repo.markEnvironmentStale()
      0 * repo.notify(*_)
      p.stopped
      p.request() == null
  }

  @Unroll
  def "edge-polling-rejection: a #status notifies failure and stops polling"() {
    given:
      def p = polling()
    when:
      p.response(p.request(), status, null, null)
    then:
      1 * repo.notify(SSEResultState.FAILURE, 'polling')
      p.stopped
      p.request() == null
    where:
      status << [400, 401, 403, 404, 429, 499]
  }

  @Unroll
  def "a #status, or a network error, keeps polling and notifies nothing"() {
    given:
      def p = polling()
    when:
      p.response(p.request(), status, null, 'char-siu')
      p.failure(p.request(), new IOException('fwend'))
    then:
      0 * repo.notify(*_)
      0 * repo.updateFeatures(*_)
      !p.stopped
    where:
      status << [500, 502, 503, 302]
  }

  @Unroll
  def "polling-poll-interval: pollIntervals #pollIntervals with 60s configured gives #expected ms"() {
    given:
      def p = polling(Duration.ofSeconds(60))
      p.response(p.request(), 200, null, "[${env('previous', '[]', 30)}]")
      def envs = pollIntervals.withIndex().collect { pi, i -> env("e${i}", '[]', pi) }.join(',')
    when:
      p.response(p.request(), 200, null, "[${envs}]")
    then:
      p.currentIntervalMs() == expected
    where:
      pollIntervals    | expected
      [30]             | 30_000
      [120]            | 120_000
      [45, 20, null]   | 20_000
      [3, 40]          | 40_000
      [5]              | 5_000
      [4, 5]           | 5_000
      []               | 60_000
      [1]              | 60_000
  }

  def "polling-poll-interval-only-on-success: a 304, 429, 502 or 503 leaves the interval unchanged"() {
    given:
      def p = polling(Duration.ofSeconds(60))
      p.response(p.request(), 200, null, "[${env('e1', '[]', 30)}]")
    when:
      p.response(p.request(), 304, null, "[${env('e1', '[]', 10)}]")
      p.response(p.request(), 502, null, "[${env('e1', '[]', 10)}]")
      p.response(p.request(), 503, null, "[${env('e1', '[]', 10)}]")
    then:
      p.currentIntervalMs() == 30_000
  }

  def "polling-zero-interval: with a configured interval of 0 a pollInterval does not start polling again"() {
    given:
      def p = polling(Duration.ZERO)
    when:
      p.response(p.request(), 200, null, "[${env('e1', '[]', 30)}]")
    then:
      p.currentIntervalMs() == 0
  }

  def "test mode: a pollInterval of at least 1 second is used"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      def p = polling(Duration.ofMillis(500))
    when:
      p.response(p.request(), 200, null, "[${env('e1', '[]', 1)}]")
    then:
      p.currentIntervalMs() == 1_000
  }

  def "needsContextChange: only until the context has been asked for, even if that failed or gave no ETag"() {
    given:
      def p = polling()
      repo.getReadiness() >> Readiness.NotReady
    expect:
      p.needsContextChange(null, '0')
    when:
      p.response(p.request(), status, null, '[]')
    then:
      !p.needsContextChange(null, '0')
    where:
      status << [200, 500]
  }

  def "needsContextChange: a server evaluated key needs one when the context differs"() {
    given:
      def p = polling()
      p.contextChange('plan=free,userkey=ling', 'sha-ling')
      p.request()
      repo.getReadiness() >> Readiness.Ready
    expect:
      !p.needsContextChange('plan=free,userkey=ling', 'sha-ling')
      p.needsContextChange('plan=paid,userkey=ling', 'sha-paid')
  }

  def "needsContextChange: a client evaluated key never needs one once it has features"() {
    given:
      serverEvaluation = false
      def p = polling()
      p.request()
      repo.getReadiness() >> Readiness.Ready
    expect:
      !p.needsContextChange('plan=paid,userkey=ling', 'sha-paid')
  }

  def "once closed no request is made"() {
    given:
      def p = polling()
    when:
      p.close()
    then:
      p.request() == null
      p.stopped
  }

  @Unroll
  def "replaced-connection: once closed, a #status to a request made before brings nothing, for the same context"() {
    given: "a request is in flight when the connection is closed, as when the config replaces it"
      def p = polling()
      p.contextChange("plan=paid,userkey=ling", "sha-paid")
      def inFlight = p.request()
      p.close()
    when:
      p.response(inFlight, status, null, "[${env("e1", "[${feature("kwong-pastry", 9)}]")}]")
    then: "neither its features, a 236 nor a rejection are used (transport.replaced_connection)"
      0 * repo.updateFeatures(*_)
      0 * repo.notify(*_)
      0 * repo.markEnvironmentStale()
    where:
      status << [200, 236, 403]
  }

  def "replaced-connection: a close while an answer is being applied waits for it, so the new connection comes after"() {
    given:
      def p = polling()
      p.contextChange("plan=paid,userkey=ling", "sha-paid")
      def inFlight = p.request()
      def order = Collections.synchronizedList([])
      Thread closing = null
      def repository = Mock(InternalFeatureRepository)
      repository.getJsonObjectMapper() >> new Jackson2ObjectMapper()
      repository.applyForContext(*_) >> { a ->
        closing = Thread.start { p.close(); order << 'closed' }
        closing.join(300)
        a[1].run()
        order << 'applied'
        true
      }
      p = new EdgePolling(repository, config, Duration.ofSeconds(60), 'Java-Test')
      p.contextChange("plan=paid,userkey=ling", "sha-paid")
      inFlight = p.request()
    when:
      p.response(inFlight, 200, null, "[${env("e1", "[${feature("kwong-pastry", 9)}]")}]")
      closing.join(2000)
    then:
      order == ['applied', 'closed']
  }

  @Unroll
  def "a #status for a context that has since changed neither stops polling nor fails: the new context is asked for"() {
    given:
      def p = polling()
      p.contextChange('plan=free,userkey=ling', 'sha-ling')
      def inFlight = p.request()
    when:
      p.contextChange('plan=paid,userkey=ling', 'sha-paid')
      p.response(inFlight, status, null, null)
    then:
      0 * repo.notify(*_)
      !p.stopped
      p.request().url.contains('contextSha=sha-paid')
    where:
      status << [400, 403]
  }

  def "a context can't start changing while an answer's features are being applied"() {
    given:
      def p = polling()
      def applying = new java.util.concurrent.CountDownLatch(1)
      def finish = new java.util.concurrent.CountDownLatch(1)
      repo.updateFeatures(_, _) >> { applying.countDown(); finish.await(5, java.util.concurrent.TimeUnit.SECONDS) }
      def answer = java.util.concurrent.CompletableFuture.runAsync {
        p.response(p.request(), 200, '"etag-ling"', "[${env('e1', "[${feature('ling')}]")}]")
      }
      applying.await(5, java.util.concurrent.TimeUnit.SECONDS)
    when: "a context change starts while the features are being applied"
      def change = java.util.concurrent.CompletableFuture.runAsync { p.contextChange('plan=paid,userkey=ling', 'sha-paid') }
      Thread.sleep(200)
    then: "it waits for them"
      !change.done
    when:
      finish.countDown()
      answer.get(5, java.util.concurrent.TimeUnit.SECONDS)
      change.get(5, java.util.concurrent.TimeUnit.SECONDS)
    then: "and then clears the old context's ETag"
      p.etag == null
  }
}
