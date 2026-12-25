package io.featurehub.client.edge

import com.fasterxml.jackson.databind.ObjectMapper
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.FeatureUpdateResult
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureStateUpdate
import spock.lang.Specification
import spock.lang.Unroll

import java.time.Duration

/**
 * featurehub-protocol.yaml featurehub_edge.feature_updates
 */
class FeatureUpdatesSpec extends Specification {
  FeatureHubConfig config
  def mapper = new Jackson2ObjectMapper()

  def setup() {
    config = Mock(FeatureHubConfig)
    config.baseUrl() >> 'http://edge.omu.co'
    config.getExtraHeaders() >> ['X-Gateway': 'chago', 'x-featurehub': 'fiona']
  }

  def "the URL keeps the API key's slashes, encodes the feature key and keeps the host's query after the path"() {
    given:
      config.baseUrlQuery() >> 'tenant=isaan'
    expect:
      FeatureUpdates.url(config, 'env/ling*kwong', 'kwong pastry/ใหม่') ==
        'http://edge.omu.co/features/env/ling*kwong/kwong%20pastry%2F%E0%B9%83%E0%B8%AB%E0%B8%A1%E0%B9%88?tenant=isaan'
  }

  def "the headers are the extra headers, never the SDK's own, and X-SDK"() {
    expect:
      FeatureUpdates.headers(config, 'Java-Test') == ['X-Gateway': 'chago', 'X-SDK': 'Java-Test']
  }

  @Unroll
  def "the body of #update is #expected"() {
    expect:
      new ObjectMapper().readValue(FeatureUpdates.body(mapper, update), Map) == expected
    where:
      update                                                            | expected
      new FeatureStateUpdate().value(true)                              | [value: true]
      new FeatureStateUpdate().value('')                                | [value: '']
      new FeatureStateUpdate().value(17.5)                              | [value: 17.5]
      new FeatureStateUpdate().lock(false)                              | [lock: false]
      new FeatureStateUpdate().updateValue(true)                        | [updateValue: true]
      new FeatureStateUpdate().value([orm: 'kornaphat']).lock(true)     | [value: '{"orm":"kornaphat"}', lock: true]
      new FeatureStateUpdate().value(['ling', 'orm'])                   | [value: '["ling","orm"]']
  }

  @Unroll
  def "a #status is #outcome"() {
    when:
      def result = FeatureUpdateResult.fromStatus(status, null)
    then:
      result.outcome == outcome
      result.success == success
      result.status == status
    where:
      status | outcome                                 | success
      200    | FeatureUpdateResult.Outcome.APPLIED      | true
      201    | FeatureUpdateResult.Outcome.APPLIED      | true
      202    | FeatureUpdateResult.Outcome.UNCHANGED    | true
      400    | FeatureUpdateResult.Outcome.INVALID      | false
      403    | FeatureUpdateResult.Outcome.FORBIDDEN    | false
      404    | FeatureUpdateResult.Outcome.NOT_FOUND    | false
      412    | FeatureUpdateResult.Outcome.NOT_POSSIBLE | false
      503    | FeatureUpdateResult.Outcome.UNAVAILABLE  | false
      500    | FeatureUpdateResult.Outcome.FAILED       | false
      204    | FeatureUpdateResult.Outcome.FAILED       | false
  }

  def "a 503's Retry-After is given in seconds or as a date"() {
    expect:
      FeatureUpdateResult.fromStatus(503, '120').retryAfter == Duration.ofSeconds(120)
      FeatureUpdateResult.fromStatus(503, 'Wed, 21 Oct 2015 07:28:00 GMT').retryAfter == Duration.ZERO
      FeatureUpdateResult.fromStatus(503, 'keep silent').retryAfter == null
      FeatureUpdateResult.fromStatus(503, null).retryAfter == null
  }

  def "a network error is FAILED with no status"() {
    when:
      def result = FeatureUpdateResult.networkFailure()
    then:
      result.outcome == FeatureUpdateResult.Outcome.FAILED
      result.status == null
      !result.success
  }

  def "a JSON value given as a map keeps its empty values"() {
    expect:
      FeatureUpdates.body(new io.featurehub.javascript.Jackson2ObjectMapper(),
        new io.featurehub.sse.model.FeatureStateUpdate().value([shop: '', tags: []])) ==
        '{"value":"{\\"shop\\":\\"\\",\\"tags\\":[]}"}'
  }
}
