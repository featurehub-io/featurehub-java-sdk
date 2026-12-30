package io.featurehub.client

import io.featurehub.client.snapshot.FeatureSnapshotStore
import io.featurehub.sse.model.FeatureState as State
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The repository's executor has several threads, but stores and listeners are told of things in the order they
 * happened. The first thing told is held up here, so anything that could overtake it does.
 */
class OrderedUpdatesSpec extends Specification {
  ClientFeatureRepository repo = new ClientFeatureRepository()
  List<String> told = new CopyOnWriteArrayList<>()

  def cleanup() {
    repo.close()
  }

  static State feature(String key, long version = 1) {
    new State().id(UUID.nameUUIDFromBytes(key.bytes)).key(key).version(version).l(false)
      .type(FeatureValueType.STRING).value('tofu')
  }

  class SlowFirst implements RawUpdateFeatureListener {
    CountDownLatch done
    SlowFirst(int expected) { done = new CountDownLatch(expected) }

    void tell(String what) { told << what; done.countDown() }
    @Override void updateFeatures(List<State> features, String source) { Thread.sleep(200); tell('set') }
    @Override void updateFeature(State feature, String source) { tell('update') }
    @Override void deleteFeature(State feature, String source) { tell('delete') }
    @Override void close() {}
  }

  def "a store is told of a full set, then the update and deletion that followed it"() {
    given:
      def store = new SlowFirst(3)
      repo.registerRawUpdateFeatureListener(store)
    when:
      repo.updateFeatures([feature('ling'), feature('orm')], 'streaming')
      repo.updateFeature(feature('ling', 2), 'streaming')
      repo.deleteFeature(feature('orm'), 'streaming')
    then:
      store.done.await(5, TimeUnit.SECONDS)
      told == ['set', 'update', 'delete']
  }

  def "a slow or failing store does not hold up another"() {
    given:
      def release = new CountDownLatch(1)
      def store = new SlowFirst(1)
      repo.registerRawUpdateFeatureListener([updateFeatures: { f, s -> release.await(); throw new RuntimeException('keep silent') }, close: {}] as RawUpdateFeatureListener)
      repo.registerRawUpdateFeatureListener(store)
    when:
      repo.updateFeatures([feature('ling')], 'streaming')
    then:
      store.done.await(5, TimeUnit.SECONDS)
    cleanup:
      release.countDown()
  }

  def "a readiness listener is told the changes in turn, so the last it hears is the current one"() {
    given:
      def heard = new CountDownLatch(1)
      repo.addReadinessListener({ r ->
        if (r == Readiness.NotReady) Thread.sleep(200)
        told << r.name()
        if (r == Readiness.Stale) heard.countDown()
      })
    when: "the features arrive, and at once the environment is stale"
      repo.updateFeatures([feature('ling')], 'streaming')
      repo.markEnvironmentStale()
    then:
      heard.await(5, TimeUnit.SECONDS)
      // Ready is told only if it is still true when its turn comes (protocol 1.28.5 nothing_from_the_old_one)
      told == ['NotReady', 'Stale'] || told == ['NotReady', 'Ready', 'Stale']
      told.last() == repo.readiness.name()
  }

  def "an invalid feature in a set is not passed on, so snapshots can still be made"() {
    given:
      def config = Mock(FeatureHubConfig) { getInternalRepository() >> repo }
      def store = new FeatureSnapshotStore(config)
    when:
      repo.updateFeatures([feature('ling'), feature('orm').key(null)], 'streaming')
      for (int i = 0; i < 100 && !store.ready; i++) Thread.sleep(20)
      def snapshot = store.featureSnapshot([userkey: 'sirilak'])
    then:
      snapshot.snapshot.features*.key == ['ling']
  }
}
