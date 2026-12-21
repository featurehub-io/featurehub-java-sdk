package io.featurehub.okhttp

import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.FeatureUpdateResult
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureStateUpdate
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * The feature updater (featurehub-protocol.yaml featurehub_edge.feature_updates).
 */
class TestClientSpec extends Specification {
  MockWebServer mockWebServer
  FeatureHubConfig config
  InternalFeatureRepository repo
  TestClient client

  def setup() {
    config = Mock()
    repo = Mock()
    repo.getJsonObjectMapper() >> new Jackson2ObjectMapper()
    config.repository >> repo
    config.internalRepository >> repo
    mockWebServer = new MockWebServer()

    def url = mockWebServer.url("/").toString()
    config.baseUrl() >> url.substring(0, url.length() - 1)
    config.apiKey() >> "env/ling*kwong"
    config.getExtraHeaders() >> ['X-Gateway': 'chago', 'X-FeatureHub': 'fiona']
    client = new TestClient(config, Duration.ofMillis(500))
  }

  def cleanup() {
    client.close()
    mockWebServer.shutdown()
  }

  def "an update is a PUT of only the fields set, with the extra headers and no sdk_version"() {
    given:
      mockWebServer.enqueue(new MockResponse().setResponseCode(200))
    when:
      def result = client.updateFeature('kwong pastry', new FeatureStateUpdate().value([orm: 'kornaphat']).lock(false))
      def req = mockWebServer.takeRequest(1, TimeUnit.SECONDS)
    then:
      req.method == 'PUT'
      req.path == '/features/env/ling*kwong/kwong%20pastry'
      req.getHeader('content-type').startsWith('application/json')
      req.getHeader('X-Gateway') == 'chago'
      req.getHeader('x-featurehub') == null
      req.body.readUtf8() == '{"value":"{\\"orm\\":\\"kornaphat\\"}","lock":false}'
      result.outcome == FeatureUpdateResult.Outcome.APPLIED
      result.success
  }

  def "a #status is #outcome, never an exception"() {
    given:
      def response = new MockResponse().setResponseCode(status)
      if (status == 503) response.setHeader('Retry-After', '30')
      mockWebServer.enqueue(response)
    when:
      def result = client.setFeatureState('juad', new FeatureStateUpdate().value(true))
    then:
      result instanceof FeatureUpdateResult
      ((FeatureUpdateResult) result).outcome == outcome
      mockWebServer.requestCount == 1
    where:
      status | outcome
      201    | FeatureUpdateResult.Outcome.APPLIED
      202    | FeatureUpdateResult.Outcome.UNCHANGED
      400    | FeatureUpdateResult.Outcome.INVALID
      403    | FeatureUpdateResult.Outcome.FORBIDDEN
      404    | FeatureUpdateResult.Outcome.NOT_FOUND
      412    | FeatureUpdateResult.Outcome.NOT_POSSIBLE
      503    | FeatureUpdateResult.Outcome.UNAVAILABLE
      500    | FeatureUpdateResult.Outcome.FAILED
  }

  def "a 503 gives its Retry-After, and is not retried"() {
    given:
      mockWebServer.enqueue(new MockResponse().setResponseCode(503).setHeader('Retry-After', '30'))
      mockWebServer.enqueue(new MockResponse().setResponseCode(200))
    when:
      def result = client.updateFeature('uni', new FeatureStateUpdate().value('tofu'))
    then:
      result.retryAfter == Duration.ofSeconds(30)
      mockWebServer.requestCount == 1
  }

  def "a timeout is FAILED with no status"() {
    given:
      mockWebServer.enqueue(new MockResponse().setResponseCode(200).setHeadersDelay(2, TimeUnit.SECONDS))
    when:
      def result = client.updateFeature('char-siu', new FeatureStateUpdate().value(true))
    then:
      result.outcome == FeatureUpdateResult.Outcome.FAILED
      result.status == null
  }
}
