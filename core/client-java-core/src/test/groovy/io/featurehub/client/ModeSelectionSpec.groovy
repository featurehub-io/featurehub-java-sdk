package io.featurehub.client

import spock.lang.Specification
import spock.lang.Unroll

import java.time.Duration
import java.util.function.Supplier

/**
 * featurehub-protocol.yaml providers.environment_variables.mode_selection: what the code chooses wins, then
 * FEATUREHUB_CONNECT_TYPE and FEATUREHUB_CONNECT_INTERVAL, then streaming.
 */
class ModeSelectionSpec extends Specification {
  static final String SERVER_KEY = 'f5e1a6b2-4c3d-4e5f-8a9b-0c1d2e3f4a5b/kwong-pastry'
  static final String CLIENT_KEY = 'f5e1a6b2-4c3d-4e5f-8a9b-0c1d2e3f4a5b/kwong*pastry'
  Map<String, String> vars = [:]
  FeatureHubClientFactory factory
  EdgeFeatureHubConfig config
  String made

  def setup() {
    FeatureHubEnvironment.setSource({ vars[it] })
    factory = Mock(FeatureHubClientFactory)
    factory.createSSEEdge(*_) >> { made = 'streaming'; return { Mock(EdgeService) } as Supplier<EdgeService> }
    factory.createRestEdge(*_) >> { args -> made = args[3] ? 'active' : 'passive'; return { Mock(EdgeService) } as Supplier<EdgeService> }
  }

  def cleanup() {
    FeatureHubEnvironment.setSource(null)
    config?.close()
  }

  EdgeFeatureHubConfig config(String key = SERVER_KEY) {
    config = new EdgeFeatureHubConfig('http://edge.omu.co', key)
    config.setEdgeSupplierFactory(factory)
    return config
  }

  String choose(EdgeFeatureHubConfig c) {
    c.getEdgeService().get()
    return made
  }

  @Unroll
  def "with nothing chosen a #what key streams"() {
    expect:
      choose(config(key)) == 'streaming'
      config.pollInterval == null
    where:
      what     | key
      'server' | SERVER_KEY
      'client' | CLIENT_KEY
  }

  def "FEATUREHUB_CONNECT_TYPE and FEATUREHUB_CONNECT_INTERVAL choose passive polling"() {
    given:
      vars['FEATUREHUB_CONNECT_TYPE'] = 'passive'
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '90s'
    expect:
      choose(config()) == 'passive'
      config.pollInterval == Duration.ofSeconds(90)
  }

  def "FEATUREHUB_CONNECT_INTERVAL alone chooses active polling"() {
    given:
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '2m'
    expect:
      choose(config()) == 'active'
      config.pollInterval == Duration.ofMinutes(2)
  }

  def "active or passive without an interval is a validation error"() {
    given:
      vars['FEATUREHUB_CONNECT_TYPE'] = 'active'
    when:
      choose(config())
    then:
      thrown(FeatureHubValidationException)
  }

  def "streaming from the environment ignores the interval"() {
    given:
      vars['FEATUREHUB_CONNECT_TYPE'] = 'streaming'
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '30s'
    expect:
      choose(config()) == 'streaming'
  }

  def "a mode chosen in code wins over the environment"() {
    given:
      vars['FEATUREHUB_CONNECT_TYPE'] = 'passive'
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '90s'
    when:
      config().streaming()
    then:
      choose(config) == 'streaming'
  }

  def "a polling mode chosen in code without an interval takes FEATUREHUB_CONNECT_INTERVAL"() {
    given:
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '45s'
    when:
      config().restActive()
    then:
      choose(config) == 'active'
      config.pollInterval == Duration.ofSeconds(45)
  }

  def "an interval given in code wins over FEATUREHUB_CONNECT_INTERVAL"() {
    given:
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '45s'
    when:
      config().restPassive(Duration.ofMinutes(10))
    then:
      choose(config) == 'passive'
      config.pollInterval == Duration.ofMinutes(10)
  }

  def "restPassive() with no interval anywhere polls every 180 seconds"() {
    when:
      config().restPassive()
    then:
      choose(config) == 'passive'
      config.pollInterval == EdgeFeatureHubConfig.DEFAULT_POLL_INTERVAL
  }

  @Unroll
  def "a poll interval of #seconds seconds given in code is a validation error"() {
    when:
      config().restActive(seconds)
    then:
      thrown(FeatureHubValidationException)
    where:
      seconds << [-1, 1, 4]
  }

  def "0 is a valid poll interval: poll once"() {
    when:
      config().restActive(0)
    then:
      choose(config) == 'active'
      config.pollInterval == Duration.ZERO
  }

  def "fromEnvironment reads the URL and the client key, then the server key"() {
    given:
      vars['FEATUREHUB_EDGE_URL'] = 'http://edge.omu.co/'
      vars['FEATUREHUB_SERVER_API_KEY'] = SERVER_KEY
    when:
      config = EdgeFeatureHubConfig.fromEnvironment()
    then:
      config.baseUrl() == 'http://edge.omu.co'
      config.apiKey() == SERVER_KEY
    when:
      config.close()
      vars['FEATUREHUB_CLIENT_API_KEY'] = CLIENT_KEY
      config = EdgeFeatureHubConfig.fromEnvironment()
    then:
      config.apiKey() == CLIENT_KEY
  }

  def "fromEnvironment without a URL is a validation error"() {
    given:
      vars['FEATUREHUB_CLIENT_API_KEY'] = CLIENT_KEY
    when:
      EdgeFeatureHubConfig.fromEnvironment()
    then:
      thrown(FeatureHubValidationException)
  }

  def "a query string on the Edge URL is kept apart from the base URL"() {
    when:
      def c = new EdgeFeatureHubConfig('http://edge.omu.co/?tenant=isaan', SERVER_KEY)
    then:
      c.baseUrl() == 'http://edge.omu.co'
      c.baseUrlQuery() == 'tenant=isaan'
    cleanup:
      c.close()
  }

  def "extra headers are kept in order"() {
    when:
      config().header('X-Gateway', 'chago').header('X-Trace', 'fiona')
    then:
      config.extraHeaders == ['X-Gateway': 'chago', 'X-Trace': 'fiona']
  }
}
