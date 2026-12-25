package io.featurehub.client.edge

import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.client.Readiness
import spock.lang.Specification

import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * featurehub-protocol.yaml providers.context_change.single_context.used_directly: a server evaluated context change
 * over a stream waits for the new context's features, for a limited time.
 */
class ContextChangeLimitSpec extends Specification {
  InternalFeatureRepository repository = Mock(InternalFeatureRepository)
  FeatureHubConfig config = Mock(FeatureHubConfig)
  EdgeRetryService retryer = Mock(EdgeRetryService)
  StreamingEdgeService<String> edge

  def setup() {
    repository.applyForContext(*_) >> { a -> a[1].run(); true }
    config.isServerEvaluation() >> true
    repository.getReadiness() >> Readiness.Stale
    edge = new StreamingEdgeService<String>(repository, config, retryer) {
      @Override
      protected void connect(StreamingConnectionTracker.Connection<String> connection) {
        // the server accepts the request and never sends anything
        if (connection != null) {
          connections.attach(connection, "kornaphat")
        }
      }

      @Override
      protected void closeConnection(String source) {
      }

      @Override
      protected long contextChangeLimitMs() {
        return 300
      }
    }
  }

  def cleanup() {
    edge.close()
  }

  def "used_directly: a server that never sends the context's features ends the change at its limit, with readiness Stale"() {
    when:
      Future<Readiness> change = edge.contextChange("userkey=orm", "sha-orm")
    then: "it waits"
      !change.done
    when:
      def readiness = change.get(3, TimeUnit.SECONDS)
    then: "and finishes at the limit"
      readiness == Readiness.Stale
  }

  def "used_directly: closing the SDK ends a change that is waiting"() {
    given:
      Future<Readiness> change = edge.contextChange("userkey=lingling kwong", "sha-ling")
    when:
      edge.close()
    then:
      change.done
  }
}
