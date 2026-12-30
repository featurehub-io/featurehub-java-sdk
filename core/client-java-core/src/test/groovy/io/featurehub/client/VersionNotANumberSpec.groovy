package io.featurehub.client

import io.featurehub.client.edge.EdgePolling
import io.featurehub.client.edge.EdgeRetryer
import io.featurehub.client.utils.FeatureStateJson
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.ExecutorService

/**
 * featurehub-protocol.yaml 1.22.0 encoding.feature_state.required_fields, conformance version-not-a-number: a feature
 * whose version is not a number, "5" included, is invalid. It is skipped, and the other features are applied.
 */
class VersionNotANumberSpec extends Specification {
  static final String ENV = '00000000-0000-4000-8000-0000000000ee'
  static final String LING = '{"id": "00000000-0000-4000-8000-000000000001", "key": "ling", "version": 2, "type": "STRING", "value": "kwong pastry", "l": false}'

  ClientFeatureRepository repo = new ClientFeatureRepository([execute: { Runnable r -> r.run() }, isShutdown: { false }, shutdownNow: { -> [] }] as ExecutorService)
  FeatureHubConfig config = Mock()

  def setup() {
    config.baseUrl() >> 'http://localhost:8085'
    config.apiKeys() >> ['default/isaan/key*kohn-kaen']
    config.apiKey() >> 'default/isaan/key*kohn-kaen'
    config.getExtraHeaders() >> [:]
    config.isServerEvaluation() >> false
    config.getInternalRepository() >> repo
  }

  static String orm(String version) {
    '{"id": "00000000-0000-4000-8000-000000000002", "key": "orm", "version": ' + version + ', "type": "STRING", "value": "omu&co", "l": false}'
  }

  def "polling: a full set with orm's version #version applies ling, and orm is not there"() {
    given:
      def polling = new EdgePolling(repo, config, Duration.ofSeconds(60), 'Java-Test')
    when:
      polling.response(polling.request(), 200, null, "[{\"id\": \"${ENV}\", \"features\": [${LING}, ${orm(version)}]}]".toString())
    then:
      repo.getFeat('ling').string == 'kwong pastry'
      !repo.getFeat('orm').exists()
      repo.readiness == Readiness.Ready
    where:
      version << ['"kwong"', '"5"']
  }

  def "streaming: a full set with orm's version #version applies ling, and a single orm with it changes nothing"() {
    given:
      def retryer = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build()
    when:
      retryer.convertSSEState(SSEResultState.FEATURES, "[${LING}, ${orm(version)}]".toString(), repo, UUID.fromString(ENV))
    then:
      repo.getFeat('ling').string == 'kwong pastry'
      !repo.getFeat('orm').exists()
    when:
      retryer.convertSSEState(SSEResultState.FEATURE, orm(version), repo, UUID.fromString(ENV))
    then:
      !repo.getFeat('orm').exists()
    cleanup:
      retryer.close()
    where:
      version << ['"kwong"', '"5"']
  }

  def "a store's read: orm with the version #version is invalid, and ling is applied"() {
    when:
      def features = FeatureStateJson.readFeatures(new Jackson2ObjectMapper(), "[${LING}, ${orm(version)}]".toString())
      repo.updateFeatures(features, 'redis-store')
    then:
      repo.getFeat('ling').string == 'kwong pastry'
      !repo.getFeat('orm').exists()
    where:
      version << ['"kwong"', '"5"', 'true', '{"v": 5}']
  }

  def "a number is still a version, and an empty string value is kept"() {
    when:
      def features = FeatureStateJson.readFeatures(new Jackson2ObjectMapper(),
        '[{"id": "00000000-0000-4000-8000-000000000003", "key": "uni", "version": 7, "type": "STRING", "value": "", "l": false}, ' + orm('"5"') + ']')
    then:
      features*.version == [7L, null]
      features[0].value == ''
  }
}
