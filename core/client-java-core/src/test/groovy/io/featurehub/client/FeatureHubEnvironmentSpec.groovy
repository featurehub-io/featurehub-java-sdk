package io.featurehub.client

import io.featurehub.client.edge.EdgeRetryer
import spock.lang.Specification
import spock.lang.Unroll

import java.time.Duration

/**
 * featurehub-protocol.yaml providers.environment_variables, and polling_transport.interval.minimum.
 */
class FeatureHubEnvironmentSpec extends Specification {
  Map<String, String> vars = [:]

  def setup() {
    FeatureHubEnvironment.setSource({ vars[it] })
  }

  def cleanup() {
    FeatureHubEnvironment.setSource(null)
  }

  @Unroll
  def "#value is the duration #expected"() {
    expect:
      FeatureHubEnvironment.parseDuration('FEATUREHUB_SSE_READ_TIMEOUT', value) == expected
    where:
      value   | expected
      '0'     | Duration.ZERO
      '250ms' | Duration.ofMillis(250)
      '30s'   | Duration.ofSeconds(30)
      '1.5s'  | Duration.ofMillis(1500)
      '6m'    | Duration.ofMinutes(6)
      '2h'    | Duration.ofHours(2)
  }

  @Unroll
  def "#value is not a duration"() {
    when:
      FeatureHubEnvironment.parseDuration('FEATUREHUB_CONNECT_INTERVAL', value)
    then:
      thrown(FeatureHubValidationException)
    where:
      value << ['30', '1m30s', '-30s', '30S', 's', '1.s', 'kwong', '1d']
  }

  def "an empty or blank variable counts as not set"() {
    given:
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '   '
    expect:
      FeatureHubEnvironment.get('FEATUREHUB_CONNECT_INTERVAL') == null
      FeatureHubEnvironment.connectInterval() == null
  }

  @Unroll
  def "FEATUREHUB_CONNECT_TYPE=#value is #expected"() {
    given:
      vars['FEATUREHUB_CONNECT_TYPE'] = value
    expect:
      FeatureHubEnvironment.connectType() == expected
    where:
      value       | expected
      'active'    | FeatureHubEnvironment.ConnectType.ACTIVE
      'PASSIVE'   | FeatureHubEnvironment.ConnectType.PASSIVE
      'Streaming' | FeatureHubEnvironment.ConnectType.STREAMING
  }

  def "an unknown FEATUREHUB_CONNECT_TYPE is a validation error"() {
    given:
      vars['FEATUREHUB_CONNECT_TYPE'] = 'kornaphat'
    when:
      FeatureHubEnvironment.connectType()
    then:
      thrown(FeatureHubValidationException)
  }

  @Unroll
  def "polling-minimum-interval: a poll interval of #interval is valid"() {
    when:
      FeatureHubEnvironment.validatePollInterval('the poll interval', interval)
    then:
      noExceptionThrown()
    where:
      interval << [Duration.ZERO, Duration.ofSeconds(5), Duration.ofMinutes(3)]
  }

  @Unroll
  def "polling-minimum-interval: a poll interval of #interval is a validation error"() {
    when:
      FeatureHubEnvironment.validatePollInterval('the poll interval', interval)
    then:
      thrown(FeatureHubValidationException)
    where:
      interval << [Duration.ofSeconds(4), Duration.ofMillis(1), Duration.ofSeconds(-1)]
  }

  def "test mode allows any interval above 0, but never a negative one"() {
    given:
      vars['FEATUREHUB_TEST_POLLING'] = 'true'
    when:
      FeatureHubEnvironment.validatePollInterval('the poll interval', Duration.ofMillis(500))
    then:
      noExceptionThrown()
      FeatureHubEnvironment.minimumServerPollIntervalSeconds() == 1
    when:
      FeatureHubEnvironment.validatePollInterval('the poll interval', Duration.ofMillis(-500))
    then:
      thrown(FeatureHubValidationException)
  }

  def "FEATUREHUB_CONNECT_INTERVAL below 5 seconds is a validation error"() {
    given:
      vars['FEATUREHUB_CONNECT_INTERVAL'] = '4s'
    when:
      FeatureHubEnvironment.connectInterval()
    then:
      thrown(FeatureHubValidationException)
  }

  def "a malformed duration in another variable is logged and the default used"() {
    given:
      vars['FEATUREHUB_SSE_READ_TIMEOUT'] = '6 minutes'
    expect:
      FeatureHubEnvironment.durationOrWarn('FEATUREHUB_SSE_READ_TIMEOUT') == null
  }

  @Unroll
  def "FEATUREHUB_SSE_BACKOFF_MULTIPLIER=#value is #expected"() {
    given:
      vars['FEATUREHUB_SSE_BACKOFF_MULTIPLIER'] = value
    expect:
      FeatureHubEnvironment.backoffMultiplier() == expected
    where:
      value  | expected
      '2'    | 2.0d
      '1.5'  | 1.5d
      '0.5'  | null
      '2s'   | null
      'uni'  | null
  }

  def "a duration longer than an int of milliseconds is the longest there can be, not a negative one"() {
    given:
      FeatureHubEnvironment.setSource { name -> name.startsWith('FEATUREHUB_SSE_') && !name.endsWith('MULTIPLIER') ? '1000h' : null }
    when:
      def retryer = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build()
    then:
      retryer.serverReadTimeoutMs == Integer.MAX_VALUE
      retryer.serverConnectTimeoutMs == Integer.MAX_VALUE
      retryer.initialRetryDelayMs == Integer.MAX_VALUE
      retryer.serverErrorRetryDelayMs == Integer.MAX_VALUE
      retryer.maximumBackoffTimeMs == Integer.MAX_VALUE
    cleanup:
      FeatureHubEnvironment.setSource(null)
      retryer?.close()
  }
}
