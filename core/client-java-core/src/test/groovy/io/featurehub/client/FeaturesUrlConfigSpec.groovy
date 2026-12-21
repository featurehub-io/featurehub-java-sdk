package io.featurehub.client

import spock.lang.Specification

import java.time.Duration
import java.util.function.Supplier

/**
 * A config for your own server's features URL (featurehub-protocol.yaml providers.source_selection and
 * default_mode.featuresUrl): no API key, polled actively by default, never streamed.
 */
class FeaturesUrlConfigSpec extends Specification {
  Map<String, String> vars = [:]
  FeatureHubClientFactory factory = Mock()
  EdgeFeatureHubConfig config
  EdgeService snapshots = Mock()

  def setup() {
    FeatureHubEnvironment.setSource({ vars[it] })
  }

  def cleanup() {
    FeatureHubEnvironment.setSource(null)
    config?.close()
  }

  EdgeFeatureHubConfig config(boolean sendContext = false) {
    config = EdgeFeatureHubConfig.forFeaturesUrl('https://omu.co/api/features?app=web', sendContext)
    config.setEdgeSupplierFactory(factory)
    config
  }

  def "it has no API key, the placeholder environment id, and its features URL"() {
    when:
      def c = config()
    then:
      c.featuresUrl == 'https://omu.co/api/features?app=web'
      c.apiKey() == ''
      c.environmentId == EdgeFeatureHubConfig.NO_API_KEY_ENVIRONMENT_ID
      !c.serverEvaluation
      config(true).serverEvaluation
  }

  def "with no interval, in code or in the environment, it is a validation error"() {
    given:
      if (type) vars['FEATUREHUB_CONNECT_TYPE'] = type
      def c = config()
      if (inCode) c.restActive()
    when:
      c.newContext()
    then:
      thrown(FeatureHubValidationException)
      0 * factory._
    where:
      type      | inCode
      null      | false
      null      | true
      'active'  | false
      'passive' | false
  }

  def "with no mode chosen it polls actively, with the factory's snapshot client"() {
    given:
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '45s'
    when:
      def edge = config().getEdgeService().get()
    then:
      1 * factory.createSnapshotEdge(_ as EdgeFeatureHubConfig, _) >> ({ snapshots } as Supplier<EdgeService>)
      0 * factory.createSSEEdge(*_)
      0 * factory.createRestEdge(*_)
      edge instanceof ActivePollingDelegateEdgeService
      config.pollInterval == Duration.ofSeconds(45)
  }

  def "passive polling may be chosen in code or with FEATUREHUB_CONNECT_TYPE"() {
    given:
      factory.createSnapshotEdge(*_) >> ({ snapshots } as Supplier<EdgeService>)
    when:
      def inCode = config().restPassive(Duration.ofSeconds(30)).getEdgeService().get()
    then:
      inCode instanceof PassivePollingDelegateEdgeService
      config.pollInterval == Duration.ofSeconds(30)
    when:
      config.close()
      vars['FEATUREHUB_CONNECT_TYPE'] = 'passive'
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '45s'
      def fromEnv = config().getEdgeService().get()
    then:
      fromEnv instanceof PassivePollingDelegateEdgeService
      config.pollInterval == Duration.ofSeconds(45)
  }

  def "streaming a features URL is a validation error"() {
    when:
      if (inCode) config().streaming() else { vars['FEATUREHUB_CONNECT_TYPE'] = 'streaming'; config() }
      config.getEdgeService()
    then:
      thrown(FeatureHubValidationException)
    where:
      inCode << [true, false]
  }

  def "an empty features URL is a validation error"() {
    when:
      EdgeFeatureHubConfig.forFeaturesUrl('  ')
    then:
      thrown(FeatureHubValidationException)
  }

  def "a factory that can't fetch snapshots says so"() {
    given:
      def plain = new FeatureHubClientFactory() {
        Supplier<EdgeService> createSSEEdge(FeatureHubConfig c, InternalFeatureRepository r) { null }
        Supplier<EdgeService> createSSEEdge(FeatureHubConfig c) { null }
        Supplier<EdgeService> createRestEdge(FeatureHubConfig c, InternalFeatureRepository r, int t, boolean d) { null }
        Supplier<EdgeService> createRestEdge(FeatureHubConfig c, int t, boolean d) { null }
        Supplier<TestApi> createTestApi(FeatureHubConfig c) { null }
      }
    when:
      plain.createSnapshotEdge(config(), null)
    then:
      thrown(UnsupportedOperationException)
  }
}
