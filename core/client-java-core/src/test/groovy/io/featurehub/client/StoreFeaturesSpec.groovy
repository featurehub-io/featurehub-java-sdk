package io.featurehub.client

import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.Executors
import java.util.function.LongFunction

/** feature-store.yaml redis_store.refresh_must_not_replace_newer: how a store gives the repository its features */
class StoreFeaturesSpec extends Specification {
  def executor = Executors.newCachedThreadPool()
  def repo = new ClientFeatureRepository(executor)
  RawUpdateFeatureListener store = Mock()

  def setup() {
    repo.registerRawUpdateFeatureListener(store)
  }

  def cleanup() {
    executor.shutdownNow()
  }

  private static FeatureState feature(String key, long version) {
    new FeatureState().id(UUID.nameUUIDFromBytes(key.bytes)).key(key).version(version).l(false)
      .type(FeatureValueType.BOOLEAN).value(true)
  }

  private Set<String> held() {
    repo.allFeatures.findAll { it.exists() }*.key.toSet()
  }

  def "a feature that arrives while a store is deciding on its features is applied after them, not removed by them"() {
    given:
      repo.updateFeatures([feature("ling", 1)], "featurehub-edge")
      Thread featureHub = null
    when:
      def applied = repo.updateFeaturesFromStore(store, { long sent ->
        featureHub = Thread.start { repo.updateFeature(feature("orm", 1), "featurehub-edge") }
        def until = System.currentTimeMillis() + 5000
        while (featureHub.alive && featureHub.state != Thread.State.BLOCKED && System.currentTimeMillis() < until) {
          Thread.sleep(5)
        }
        [feature("ling", 2)]
      } as LongFunction, "redis-store")
      featureHub.join(5000)
    then:
      applied
      held() == ["ling", "orm"].toSet()
  }

  def "a store is given the number of updates it has been sent, but for those of stores, and may change nothing"() {
    given:
      def counts = []
      def count = { RawUpdateFeatureListener l ->
        repo.updateFeaturesFromStore(l, { long sent -> counts << sent; null } as LongFunction, "redis-store")
      }
    when:
      def applied = count(store)
      repo.updateFeatures([feature("ling", 1)], "featurehub-edge")
      repo.updateFeature(feature("orm", 1), "featurehub-edge")
      repo.deleteFeature(feature("orm", 1), "featurehub-edge")
      repo.updateFeatures([feature("ling", 1)], "local-yaml-store")
      count(store)
      count(Mock(RawUpdateFeatureListener))
    then:
      !applied
      counts == [0L, 3L, -1L]
      held() == ["ling"].toSet()
  }
}
