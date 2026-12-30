package io.featurehub.client.snapshot

import io.featurehub.client.ClientFeatureRepository
import io.featurehub.client.ExtendedFeatureValueInterceptor
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.client.InvalidContextException
import io.featurehub.sse.model.FeatureRolloutStrategy
import io.featurehub.sse.model.FeatureRolloutStrategyAttribute
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.RolloutStrategyAttributeConditional
import io.featurehub.sse.model.RolloutStrategyFieldType
import spock.lang.Specification

import java.util.concurrent.ExecutorService

/** feature-snapshot-protocol.yaml server.snapshot_store and snapshot_api, against a real repository */
class FeatureSnapshotStoreSpec extends Specification {
  ClientFeatureRepository repo
  FeatureHubConfig config = Mock()
  UUID envId = UUID.fromString('a1b2c3d4-0000-4000-8000-0000000000aa')
  UUID colourId = UUID.fromString('00000000-0000-4000-8000-00000000000c')
  UUID lingId = UUID.fromString('00000000-0000-4000-8000-00000000000a')

  def setup() {
    def executor = Mock(ExecutorService)
    executor.execute(_) >> { Runnable r -> r.run() }
    executor.isShutdown() >> false
    repo = new ClientFeatureRepository(executor)
    config.getInternalRepository() >> repo
  }

  FeatureState colour(long version = 1, String value = 'blue') {
    new FeatureState().id(colourId).key('colour').version(version).l(false).environmentId(envId)
      .type(FeatureValueType.STRING).value(value).featureProperties([shop: 'omu&co'])
      .strategies([new FeatureRolloutStrategy().id('nz').value('green').attributes([
        new FeatureRolloutStrategyAttribute().conditional(RolloutStrategyAttributeConditional.EQUALS)
          .fieldName('country').values(['nz']).type(RolloutStrategyFieldType.STRING)])])
  }

  FeatureState ling(long version = 1) {
    new FeatureState().id(lingId).key('ling').version(version).l(true).environmentId(envId)
      .type(FeatureValueType.BOOLEAN).value(true)
  }

  def "store-not-ready: before its first full set every snapshot is a not-ready error"() {
    given:
      def store = new FeatureSnapshotStore(config)
    when:
      store.featureSnapshot(null)
    then:
      thrown(SnapshotNotReadyException)
      !store.ready
    when:
      store.etag(null, false)
    then:
      thrown(SnapshotNotReadyException)
  }

  def "store-refuses: a server-evaluated key never attaches, and every snapshot is not ready"() {
    given:
      config.isServerEvaluation() >> true
      def store = new FeatureSnapshotStore(config)
    when:
      repo.updateFeatures([ling()], 'featurehub-edge')
      store.featureSnapshot([country: 'nz'])
    then:
      !store.connected
      thrown(SnapshotNotReadyException)
  }

  def "store-seeds: attached after another store loaded features, it is ready with them"() {
    given:
      repo.updateFeatures([ling()], 'redis-store')
    when:
      def store = new FeatureSnapshotStore(config)
    then:
      store.ready
      store.featureSnapshot(null).snapshot.features*.key == ['ling']
  }

  def "evaluate-for-context: values only, the strategy's for nz and the feature's own for au"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour(), ling()], 'featurehub-edge')
    when:
      def nz = store.featureSnapshot([country: 'nz']).snapshot.features.find { it.key == 'colour' }
      def au = store.featureSnapshot([country: 'au']).snapshot.features.find { it.key == 'colour' }
    then:
      nz.value == 'green'
      nz.v == 'nz'
      nz.strategies == null
      nz.featureProperties == [shop: 'omu&co']
      nz.environmentId == envId
      nz.version == 1
      au.value == 'blue'
      au.v == null
      au.strategies == null
  }

  def "snapshot-api-choice: no context evaluates as an empty one by default, strategies only when asked, a context always evaluates"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
    expect: "the default evaluates, as does an empty context"
      store.featureSnapshot(null).snapshot.features[0].strategies == null
      store.featureSnapshot([:]).snapshot.features[0].value == 'blue'
      store.featureSnapshot([:], true).snapshot.features[0].strategies.size() == 1
      store.featureSnapshot(null, true).snapshot.features[0].strategies[0].value == 'green'
      store.featureSnapshot([country: 'nz'], true).snapshot.features[0].strategies == null
      store.featureSnapshot([country: 'nz'], true).snapshot.features[0].value == 'green'
  }

  def "snapshot-form-etag: the evaluated and as-delivered forms of the same features have different ETags"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
    expect:
      store.featureSnapshot(null).etag != store.featureSnapshot(null, true).etag
      store.etag(null, false) == store.featureSnapshot(null).etag
      store.etag(null, true) == store.featureSnapshot(null, true).etag
      store.featureSnapshot(null).etag == SnapshotSha.etag(store.featureSnapshot(null).snapshot.sha)
  }

  def "snapshot-sha-per-context: two contexts differ, the same one in any order is the same"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
    expect:
      store.featureSnapshot([country: 'nz']).snapshot.sha != store.featureSnapshot([country: 'au']).snapshot.sha
      store.featureSnapshot([userkey: 'ling', country: 'nz']).snapshot.sha ==
        store.featureSnapshot([country: 'nz', targetingKey: 'ling']).snapshot.sha
  }

  def "store-follows-repository: a full set, a newer update, a stale one and a delete"() {
    given:
      def store = new FeatureSnapshotStore(config)
    when:
      repo.updateFeatures([colour(), ling()], 'featurehub-edge')
      repo.updateFeature(colour(3, 'kwong pastry'), 'featurehub-edge')
      repo.updateFeature(ling(0), 'featurehub-edge')
      repo.deleteFeature(ling(1), 'featurehub-edge')
      def asDelivered = store.featureSnapshot(null, true).snapshot
    then:
      asDelivered.features*.key == ['colour']
      asDelivered.features[0].version == 3
      asDelivered.features[0].value == 'kwong pastry'
      asDelivered.sha == SnapshotSha.sha(SnapshotSha.featuresInput(repo.allFeatures.collect {
        new FeatureState().id(it.id ? UUID.fromString(it.id) : null).version(3) }), false, null)
  }

  def "lock-only-change: a same-version update whose lock alone differs is taken"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
    when:
      store.updateFeature(colour().l(true), 'featurehub-edge')
    then:
      store.featureSnapshot(null, true).snapshot.features[0].l
  }

  def "copy.on_update 2.4.1: a same-version update whose strategies alone differ is taken"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
      def other = colour()
      other.strategies[0].attributes[0].values(['th'])
    when:
      repo.updateFeature(other, 'featurehub-edge')
      store.updateFeature(other, 'featurehub-edge')
    then:
      store.featureSnapshot(null, true).snapshot.features[0].strategies[0].attributes[0].values == ['th']
  }

  def "copy.on_update 2.4.1: a feature renamed at the same version replaces itself, by id"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
      def renamed = colour().key('kwong-pastry-colour')
    when:
      repo.updateFeature(renamed, 'featurehub-edge')
      store.updateFeature(renamed, 'featurehub-edge')
    then:
      store.featureSnapshot(null, true).snapshot.features*.key == ['kwong-pastry-colour']
  }

  def "snapshot-store-out-of-date-store: a #source's #how from before FeatureHub's rename does not change the copy"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour().key('kwong-pastry-colour')], 'featurehub-edge')
    when:
      apply(repo, colour(), source)
    then:
      repo.getFeat('kwong-pastry-colour').string == 'blue'
      !repo.getFeat('colour').exists()
      store.featureSnapshot(null, true).snapshot.features*.key == ['kwong-pastry-colour']
    when: "the store then has a newer version, which is applied"
      apply(repo, colour(2, 'tofu').key('kwong-pastry-newer'), source)
    then:
      store.featureSnapshot(null, true).snapshot.features*.key == ['kwong-pastry-newer']
    where:
      how             | source             | apply
      'full set'      | 'redis-store'      | { ClientFeatureRepository r, FeatureState f, String s -> r.updateFeatures([f], s) }
      'single update' | 'redis-store'      | { ClientFeatureRepository r, FeatureState f, String s -> r.updateFeature(f, s) }
      'full set'      | 'local-session-store' | { ClientFeatureRepository r, FeatureState f, String s -> r.updateFeatures([f], s) }
  }

  def "a same-version update is taken only when its value, v or type differ"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
    when:
      store.updateFeature(colour(1, 'tofu'), 'featurehub-edge')
    then:
      store.featureSnapshot(null, true).snapshot.features[0].value == 'tofu'
    when:
      store.updateFeature(colour(0, 'char-siu'), 'featurehub-edge')
    then:
      store.featureSnapshot(null, true).snapshot.features[0].value == 'tofu'
  }

  def "evaluate-ignores-interceptors: a value interceptor does not change a snapshot"() {
    given:
      repo.registerValueInterceptor(new ExtendedFeatureValueInterceptor() {
        @Override
        ExtendedFeatureValueInterceptor.ValueMatch getValue(String key, InternalFeatureRepository r, FeatureState raw) {
          new ExtendedFeatureValueInterceptor.ValueMatch(true, 'abu chicken kwong')
        }
      })
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
    expect:
      repo.getFeat('colour').string == 'abu chicken kwong'
      store.featureSnapshot([country: 'nz']).snapshot.features[0].value == 'green'
  }

  def "a copy is as delivered: changing a snapshot never changes the store"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
    when:
      store.featureSnapshot(null, true).snapshot.features[0].strategies[0].value('juad')
    then:
      store.featureSnapshot(null, true).snapshot.features[0].strategies[0].value == 'green'
  }

  def "a feature the repository no longer has is left out, and asking never makes a placeholder"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour(), ling()], 'featurehub-edge')
    when: "the store hasn't heard of the delete yet"
      repo.@features.remove('ling')
      def features = store.featureSnapshot([country: 'nz']).snapshot.features
    then:
      features*.key == ['colour']
      !repo.featureKeys.contains('ling')
  }

  def "an invalid context is an error the server answers 400"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
    when:
      store.featureSnapshot([shop: [name: 'omu&co']])
    then:
      thrown(InvalidContextException)
  }

  def "close drops the copy"() {
    given:
      def store = new FeatureSnapshotStore(config)
      repo.updateFeatures([colour()], 'featurehub-edge')
    when:
      store.close()
      store.featureSnapshot(null)
    then:
      thrown(SnapshotNotReadyException)
  }

  def "an empty string is a value: the store keeps it, in its features and their strategies"() {
    given:
      def store = new FeatureSnapshotStore(config)
      def empty = colour(2, '')
      empty.strategies[0].value('')
    when:
      repo.updateFeatures([empty, ling()], 'featurehub-edge')
      def withStrategies = store.featureSnapshot(null, true).snapshot.features.find { it.key == 'colour' }
      def evaluated = store.featureSnapshot([country: 'th']).snapshot.features.find { it.key == 'colour' }
      def matched = store.featureSnapshot([country: 'nz']).snapshot.features.find { it.key == 'colour' }
    then:
      withStrategies.value == ''
      withStrategies.strategies[0].value == ''
      evaluated.value == ''
      matched.value == ''
  }
}
