package io.featurehub.client.jersey

import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.FeatureUpdateResult
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureStateUpdate
import spock.lang.Specification

import jakarta.ws.rs.ProcessingException
import java.time.Duration

/**
 * The feature updater (featurehub-protocol.yaml featurehub_edge.feature_updates).
 */
class TestSDKClientSpec extends Specification {
  FeatureService featureService
  FeatureHubConfig config
  TestSDKClient client

  def setup() {
    featureService = Mock()
    def repo = Mock(InternalFeatureRepository)
    repo.getJsonObjectMapper() >> new Jackson2ObjectMapper()
    config = Mock()
    config.internalRepository >> repo
    config.baseUrl() >> 'http://edge.omu.co'
    config.apiKey() >> 'env/ling*kwong'
    config.getExtraHeaders() >> ['X-Gateway': 'chago', 'X-FeatureHub': 'fiona']
    client = new TestSDKClient(config, featureService)
  }

  def "an update is a PUT of only the fields set, with the extra headers"() {
    when:
      def result = client.updateFeature('kwong pastry', new FeatureStateUpdate().value([orm: 'kornaphat']).lock(false))
    then:
      1 * featureService.put('http://edge.omu.co/features/env/ling*kwong/kwong%20pastry',
        '{"value":"{\\"orm\\":\\"kornaphat\\"}","lock":false}',
        { it['X-Gateway'] == 'chago' && !it.containsKey('X-FeatureHub') && it['X-SDK'] }) >>
        new FeatureService.EdgeResponse(200, null, null, null)
      result.outcome == FeatureUpdateResult.Outcome.APPLIED
  }

  def "a 503 gives its Retry-After"() {
    when:
      def result = client.updateFeature('uni', new FeatureStateUpdate().value('tofu'))
    then:
      1 * featureService.put(*_) >> new FeatureService.EdgeResponse(503, null, '30', null)
      result.outcome == FeatureUpdateResult.Outcome.UNAVAILABLE
      result.retryAfter == Duration.ofSeconds(30)
  }

  def "a network error is FAILED with no status, never an exception"() {
    when:
      def result = client.setFeatureState('juad', new FeatureStateUpdate().value(true))
    then:
      1 * featureService.put(*_) >> { throw new ProcessingException('always wonder') }
      result instanceof FeatureUpdateResult
      ((FeatureUpdateResult) result).outcome == FeatureUpdateResult.Outcome.FAILED
      ((FeatureUpdateResult) result).status == null
  }
}
