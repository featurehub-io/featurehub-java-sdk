package io.featurehub.client

import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.TimeUnit

/**
 * Read-only mode (feature-store.yaml read_only, featurehub-protocol.yaml providers.source_selection): a client-evaluated
 * API key that only names the environment, features from a shared store alone, and no FeatureHub connection.
 */
class ReadOnlyConfigSpec extends Specification {
  static final String CLIENT_KEY = 'default/0d6f9b3e-8f3a-4a8e-9c6d-3a5b1e2f4c7d/ling*orm'
  static final String SERVER_KEY = 'default/0d6f9b3e-8f3a-4a8e-9c6d-3a5b1e2f4c7d/kwong-pastry'

  Map<String, String> vars = [:]
  FeatureHubClientFactory factory = Mock()
  EdgeFeatureHubConfig config
  RawUpdateFeatureListener store = Mock()

  def setup() {
    FeatureHubEnvironment.setSource({ vars[it] })
  }

  def cleanup() {
    FeatureHubEnvironment.setSource(null)
    config?.close()
  }

  EdgeFeatureHubConfig readOnly(String key = CLIENT_KEY) {
    config = EdgeFeatureHubConfig.readOnly(key)
    config.setEdgeSupplierFactory(factory)
    config
  }

  def "a read-only config names the environment by its key and is client evaluated"() {
    when:
      def c = readOnly()
    then:
      c.readOnly
      c.apiKey() == CLIENT_KEY
      c.environmentId == UUID.fromString('0d6f9b3e-8f3a-4a8e-9c6d-3a5b1e2f4c7d')
      !c.serverEvaluation
      c.baseUrl() == ''
  }

  def "an ordinary config is not read-only"() {
    expect:
      !new EdgeFeatureHubConfig('http://localhost:8064', CLIENT_KEY).readOnly
      !new EdgeFeatureHubConfig().readOnly
      !EdgeFeatureHubConfig.forFeaturesUrl('http://localhost/features').readOnly
  }

  def "read-only-refuses: no API key or a server-evaluated one is a validation error"() {
    when:
      EdgeFeatureHubConfig.readOnly(key)
    then:
      thrown(FeatureHubValidationException)
    where:
      key << [null, '', '   ', SERVER_KEY, 'ling*orm', 'default/not-an-environment/ling*orm']
  }

  def "read-only-refuses: an API key and no host, with read-only not asked for, is still an error"() {
    when:
      new EdgeFeatureHubConfig('', CLIENT_KEY)
    then:
      thrown(FeatureHubValidationException)
  }

  def "read-only-refuses: with no shared store it is a validation error when it starts"() {
    given:
      def c = readOnly()
    when:
      c.newContext()
    then:
      thrown(FeatureHubValidationException)
    when:
      c.waitForReady(10, TimeUnit.MILLISECONDS)
    then:
      thrown(FeatureHubValidationException)
    when:
      c.init(10, TimeUnit.MILLISECONDS)
    then:
      thrown(FeatureHubValidationException)
  }

  def "the API key comes from FEATUREHUB_CLIENT_API_KEY when the code gives none, and the host is ignored"() {
    given:
      vars['FEATUREHUB_CLIENT_API_KEY'] = CLIENT_KEY
      vars['FEATUREHUB_EDGE_URL'] = 'http://localhost:8064'
    when:
      config = EdgeFeatureHubConfig.readOnly()
    then:
      config.readOnly
      config.apiKey() == CLIENT_KEY
      config.baseUrl() == ''
  }

  def "FEATUREHUB_SERVER_API_KEY is ignored, set alongside FEATUREHUB_CLIENT_API_KEY or in place of a key in code"() {
    given:
      vars['FEATUREHUB_CLIENT_API_KEY'] = CLIENT_KEY
      vars['FEATUREHUB_SERVER_API_KEY'] = SERVER_KEY
    when:
      def fromEnv = EdgeFeatureHubConfig.readOnly()
      def inCode = EdgeFeatureHubConfig.readOnly('default/0d6f9b3e-8f3a-4a8e-9c6d-3a5b1e2f4c7d/orm*korn')
    then:
      fromEnv.apiKey() == CLIENT_KEY
      inCode.apiKey() == 'default/0d6f9b3e-8f3a-4a8e-9c6d-3a5b1e2f4c7d/orm*korn'
    cleanup:
      fromEnv?.close()
      inCode?.close()
  }

  def "without FEATUREHUB_CLIENT_API_KEY it is a validation error, even with a server key in the environment"() {
    given:
      vars['FEATUREHUB_SERVER_API_KEY'] = SERVER_KEY
      vars['FEATUREHUB_EDGE_URL'] = 'http://localhost:8064'
    when:
      EdgeFeatureHubConfig.readOnly()
    then:
      thrown(FeatureHubValidationException)
  }

  def "read-only-loads: with a shared store it makes no connection, whatever the mode or FEATUREHUB_ variables say"() {
    given:
      vars['FEATUREHUB_EDGE_URL'] = 'http://localhost:8064'
      vars['FEATUREHUB_CONNECT_TYPE'] = 'streaming'
      def c = readOnly()
      c.streaming()
      c.sharedStoreAttached(store)
    and: "the store loads its features"
      c.internalRepository.updateFeatures([new FeatureState().id(UUID.randomUUID()).key('keep-silent').version(1)
                                             .type(FeatureValueType.BOOLEAN).value(true).l(false)], 'redis-store')
    when:
      def ready = c.waitForReady(1, TimeUnit.SECONDS)
      def ctx = c.newContext().build().get()
    then:
      ready
      ctx.isEnabled('keep-silent')
      0 * factory._
  }

  def "it is not ready until the store has features, and then is"() {
    given:
      def c = readOnly()
      c.sharedStoreAttached(store)
    when:
      def early = c.waitForReady(50, TimeUnit.MILLISECONDS)
      c.internalRepository.updateFeatures([], 'redis-store')
    then:
      !early
      c.waitForReady(1, TimeUnit.SECONDS)
      c.readiness == Readiness.Ready
  }

  def "on shutdown it closes the shared store, which it doesn't follow the repository's updates through"() {
    given:
      def c = readOnly()
      c.sharedStoreAttached(store)
    when:
      c.close()
    then:
      1 * store.close()
  }
}
