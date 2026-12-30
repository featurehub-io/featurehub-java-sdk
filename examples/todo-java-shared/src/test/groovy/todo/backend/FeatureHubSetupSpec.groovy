package todo.backend

import io.featurehub.client.EdgeFeatureHubConfig
import spock.lang.Specification

/**
 * The todo server handles many users, so it refuses a server-evaluated key, which is for one user
 * (featurehub-protocol.yaml providers.context_change.single_context.one_user).
 */
class FeatureHubSetupSpec extends Specification {
  def "a server-evaluated key is refused"() {
    when:
      FeatureHubSetup.requireClientEvaluated(new EdgeFeatureHubConfig('http://localhost:8064',
        'default/a1b2c3d4-0000-4000-8000-000000000001/ling'))
    then:
      def e = thrown(IllegalStateException)
      e.message.contains('client-evaluated')
      !e.message.contains('ling')
  }

  def "a client-evaluated key is accepted"() {
    given:
      def config = new EdgeFeatureHubConfig('http://localhost:8064',
        'default/a1b2c3d4-0000-4000-8000-000000000001/ling*kwong')
    expect:
      FeatureHubSetup.requireClientEvaluated(config).is(config)
  }
}
