package io.featurehub.okhttp

import io.featurehub.client.ActivePollingDelegateEdgeService
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.client.PassivePollingDelegateEdgeService
import io.featurehub.client.Readiness
import io.featurehub.client.edge.EdgeRetryer
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.SSEResultState
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import spock.lang.Specification

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The OKHttp polling client's wiring: the rules it follows are EdgePolling's (core EdgePollingSpec), these check
 * that what it sends and receives reaches them.
 */
class RestClientSpec extends Specification {
  RestClient client
  MockWebServer mockWebServer
  FeatureHubConfig config
  InternalFeatureRepository repo
  Map<String, String> extraHeaders = [:]

  static final String ENV = 'b4e1d6a2-6f3c-4e8b-9a2d-0c1f2e3d4a5b'

  def setup() {
    config = Mock()
    repo = Mock()
    repo.applyForContext(*_) >> { a -> a[1].run(); true }
    repo.getJsonObjectMapper() >> new Jackson2ObjectMapper()
    config.repository >> repo
    mockWebServer = new MockWebServer()

    def url = mockWebServer.url("/").toString()
    config.baseUrl() >> url.substring(0, url.length() - 1)
    config.apiKeys() >> ["ling", "orm"]
    config.serverEvaluation >> true
    config.getExtraHeaders() >> { extraHeaders }
    client = new RestClient(config, EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().rest().build(), 0)
  }

  def cleanup() {
    client.close()
    mockWebServer.shutdown()
  }

  static String body(String features = '[]', Integer pollInterval = null) {
    return """[{"id": "${ENV}", "features": ${features}${pollInterval == null ? '' : ", \"pollInterval\": ${pollInterval}"}}]"""
  }

  MockResponse response(int status, String body = null, Map<String, String> headers = [:]) {
    def r = new MockResponse().setResponseCode(status)
    if (body != null) r.setBody(body)
    headers.each { k, v -> r.setHeader(k, v) }
    return r
  }

  def "a poll asks for every API key, the context and sdk_version 2, and applies what comes back"() {
    given:
      mockWebServer.enqueue(response(200, body('[{"id": "' + UUID.randomUUID() + '", "key": "kwong", "version": 1, "type": "BOOLEAN", "value": true}]')))
    when:
      def future = client.contextChange("userkey=ling", "sha-ling")
      def req = mockWebServer.takeRequest()
      future.get()
    then:
      req.path == '/features?apiKey=ling&apiKey=orm&contextSha=sha-ling&sdk_version=2'
      req.getHeader('x-featurehub') == 'userkey=ling'
      req.getHeader('X-SDK').startsWith('Java-OKHTTP')
      1 * repo.updateFeatures({ it*.key == ['kwong'] && it[0].environmentId.toString() == ENV }, "polling")
  }

  def "the ETag of an applied response is sent with the next poll, and still after a 304"() {
    given:
      mockWebServer.enqueue(response(200, body(), [etag: '"etag-isaan"']))
      mockWebServer.enqueue(response(304))
      mockWebServer.enqueue(response(304))
    when:
      3.times { client.poll().get() }
      def reqs = (1..3).collect { mockWebServer.takeRequest() }
    then:
      reqs[0].getHeader('If-None-Match') == null
      reqs[1].getHeader('If-None-Match') == '"etag-isaan"'
      reqs[2].getHeader('If-None-Match') == '"etag-isaan"'
      1 * repo.updateFeatures(_, "polling")
  }

  def "Cache-Control is ignored, a pollInterval in the body replaces the interval"() {
    given:
      client = new RestClient(config, EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().rest().build(), 60)
      mockWebServer.enqueue(response(200, body(), ['cache-control': 'max-age=20']))
      mockWebServer.enqueue(response(200, body('[]', 30)))
    when:
      client.poll().get()
    then:
      client.currentIntervalMs() == 60_000
    when:
      client.poll().get()
    then:
      client.currentIntervalMs() == 30_000
      client.currentInterval() == 30
  }

  def "a 236 applies the features, marks the environment stale and stops polling"() {
    given:
      mockWebServer.enqueue(response(236, body()))
    when:
      client.poll().get()
      client.poll().get()
    then:
      1 * repo.updateFeatures(_, "polling")
      1 * repo.markEnvironmentStale()
      client.stopped
      mockWebServer.requestCount == 1
  }

  def "a #status notifies failure and stops polling, whatever the readiness"() {
    given:
      mockWebServer.enqueue(response(status))
    when:
      client.poll().get()
      def polled = client.poll()
      def changed = client.contextChange("userkey=orm", "sha-orm")
    then:
      1 * repo.notify(SSEResultState.FAILURE, "polling")
      client.stopped
      polled.done
      changed.done
      mockWebServer.requestCount == 1
    where:
      status << [400, 401, 403, 404, 429]
  }

  def "a #status, or a server that can't be reached, keeps polling and notifies nothing"() {
    given:
      mockWebServer.enqueue(response(status, 'keep silent'))
    when:
      def result = client.poll().get()
    then:
      result == Readiness.Ready
      _ * repo.getReadiness() >> Readiness.Ready
      0 * repo.notify(*_)
      0 * repo.updateFeatures(*_)
      !client.stopped
    when:
      mockWebServer.shutdown()
      client.poll().get()
    then:
      0 * repo.notify(*_)
      !client.stopped
    where:
      status << [500, 503]
  }

  def "a 200 that is not an array of environments is ignored"() {
    given:
      mockWebServer.enqueue(response(200, """{"id": "${ENV}", "features": []}"""))
    when:
      client.poll().get()
    then:
      0 * repo.updateFeatures(*_)
      0 * repo.notify(*_)
      !client.stopped
  }

  def "extra headers are sent, but never in place of the SDK's own"() {
    given:
      extraHeaders = ['X-Gateway': 'chago', 'X-FeatureHub': 'fiona', 'If-None-Match': 'tofu']
      mockWebServer.enqueue(response(500))
    when:
      def future = client.poll()
      def req = mockWebServer.takeRequest()
      future.get()
    then:
      req.getHeader('X-Gateway') == 'chago'
      req.getHeader('x-featurehub') == null
      req.getHeader('If-None-Match') == null
  }

  def "polling uses the buildRequest hook, so subclasses can add to the request"() {
    given: "a client that adds a header"
      def hooked = new RestClient(config, EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().rest().build(), 0) {
        @Override
        protected okhttp3.Request buildRequest(okhttp3.Request.Builder requestBuilder) {
          return requestBuilder.addHeader("Authorization", "Bearer kornaphat").build()
        }
      }
      mockWebServer.enqueue(response(500))
    when:
      def future = hooked.poll()
      def req = mockWebServer.takeRequest()
      future.get()
    then:
      req.getHeader("Authorization") == "Bearer kornaphat"
    cleanup:
      hooked.close()
  }

  def "once FeatureHub rejects us, active polling stops"() {
    given:
      repo.getExecutor() >> Executors.newSingleThreadExecutor()
      def polling = new ActivePollingDelegateEdgeService(client, repo)
      mockWebServer.enqueue(response(404))
      5.times { mockWebServer.enqueue(response(500)) }
    when:
      polling.poll().get()
      Thread.sleep(500)
    then:
      mockWebServer.requestCount == 1
    cleanup:
      polling.close()
  }

  def "with an interval of 0, active polling makes exactly one request"() {
    given:
      repo.getExecutor() >> Executors.newSingleThreadExecutor()
      def polling = new ActivePollingDelegateEdgeService(client, repo)
      5.times { mockWebServer.enqueue(response(200, body('[]', 5))) }
    when:
      polling.poll().get()
      Thread.sleep(500)
    then:
      mockWebServer.requestCount == 1
      !client.stopped
    cleanup:
      polling.close()
  }

  def "closing polling after FeatureHub rejected us still shuts down the client"() {
    given:
      repo.getExecutor() >> Executors.newSingleThreadExecutor()
      def polling = new PassivePollingDelegateEdgeService(client, repo)
      mockWebServer.enqueue(response(404))
      polling.poll().get()
      assert client.isStopped()
    when:
      polling.close()
    then:
      client.client.dispatcher().executorService().isShutdown()
  }

  def "a server evaluated context change makes a request only for a new context"() {
    given:
      repo.getReadiness() >> Readiness.Ready
      mockWebServer.enqueue(response(200, body(), [etag: '"etag-ling"']))
      client.contextChange("plan=free,userkey=ling", "sha-ling").get()
    expect:
      !client.needsContextChange("plan=free,userkey=ling", "sha-ling")
      client.needsContextChange("plan=paid,userkey=ling", "sha-paid")
      mockWebServer.takeRequest(1, TimeUnit.SECONDS) != null
  }
}
