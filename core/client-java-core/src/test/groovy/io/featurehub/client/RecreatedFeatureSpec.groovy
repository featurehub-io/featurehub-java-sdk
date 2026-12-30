package io.featurehub.client

import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.ExecutorService

/**
 * featurehub-protocol.yaml repository.update_rule_other_feature (conformance recreated-feature), and
 * feature-store.yaml read_only.repository.full_sets, which the shared store's set applies with force.
 */
class RecreatedFeatureSpec extends Specification {
  ClientFeatureRepository repo
  UUID id1 = UUID.fromString('00000000-0000-4000-8000-000000000001')
  UUID id2 = UUID.fromString('00000000-0000-4000-8000-000000000002')

  def setup() {
    def exec = [execute: { Runnable cmd -> cmd.run() }, shutdownNow: { -> }, isShutdown: { false }] as ExecutorService
    repo = new ClientFeatureRepository(exec)
    repo.updateFeatures([ling(id1, 7, 'omu&co')], 'featurehub-edge')
  }

  static FeatureState ling(UUID id, long version, String value) {
    new FeatureState().id(id).key('ling-orm').version(version).type(FeatureValueType.STRING).value(value).l(false)
  }

  String held() {
    repo.getFeat('ling-orm').string
  }

  def "recreated-feature: a full set from FeatureHub with the key and another id replaces the held one, whatever the versions"() {
    when:
      repo.updateFeatures([ling(id2, 1, 'kwong pastry')], 'featurehub-edge')
    then:
      held() == 'kwong pastry'
    when: "the old feature's id now counts as gone: a late update to it is still judged by the update rule"
      repo.updateFeatures([ling(id2, 2, 'chago')], 'featurehub-edge')
    then:
      held() == 'chago'
  }

  def "lock-only-change: a feature whose lock alone differs, at the same version, replaces the one held"() {
    given:
      def changes = 0
      repo.getFeat('ling-orm').addListener({ changes++ } as FeatureListener)
    when:
      repo.updateFeature(ling(id1, 7, 'omu&co').l(true), 'featurehub-edge')
    then:
      repo.getFeat('ling-orm').locked
      changes == 1
    when: "and back again, in a full set"
      repo.updateFeatures([ling(id1, 7, 'omu&co')], 'featurehub-edge')
    then:
      !repo.getFeat('ling-orm').locked
      changes == 2
  }

  def "a late delete of the old feature's id leaves a feature made again with the same key"() {
    given:
      repo.updateFeatures([ling(id2, 1, 'kwong pastry')], 'featurehub-edge')
    when:
      repo.deleteFeature(new FeatureState().id(id1).key('ling-orm').version(8), 'streaming')
    then:
      held() == 'kwong pastry'
    when: "a delete with its own id removes it"
      repo.deleteFeature(new FeatureState().id(id2).key('ling-orm').version(2), 'streaming')
    then:
      !repo.getFeat('ling-orm').exists()
  }

  def "a delete with an id still removes a feature held with no id, by key"() {
    given:
      repo.updateFeatures([new FeatureState().key('kornaphat').version(1).type(FeatureValueType.BOOLEAN).value(true).l(false)], 'local-yaml-store')
    when:
      repo.deleteFeature(new FeatureState().id(id2).key('kornaphat').version(2), 'streaming')
    then:
      !repo.getFeat('kornaphat').exists()
  }

  def "a delete with no id is matched by key"() {
    when:
      repo.deleteFeature(new FeatureState().key('ling-orm'), 'streaming')
    then:
      !repo.getFeat('ling-orm').exists()
  }

  def "recreated-feature: a single update, or a full set from a store that only shares, follows the update rule"() {
    when:
      repo.updateFeature(ling(id2, 1, 'kwong pastry'), 'featurehub-edge')
    then:
      held() == 'omu&co'
    when:
      repo.updateFeatures([ling(id2, 1, 'kwong pastry')], source)
    then:
      held() == 'omu&co'
    where:
      source << ['redis-store', 'local-yaml-store', 'memcache-store', 'local-session-store', 'snapshot-store']
  }

  def "recreated-feature: a full set with the same id and a lower version is still rejected"() {
    when:
      repo.updateFeatures([ling(id1, 6, 'kwong pastry')], 'featurehub-edge')
    then:
      held() == 'omu&co'
  }

  def "read_only.repository.full_sets: a forced set replaces whatever the versions, and the same feature is no change"() {
    given:
      def changes = 0
      repo.getFeat('ling-orm').addListener({ changes++ } as FeatureListener)
    when: "the same feature, forced"
      repo.updateFeatures([ling(id1, 7, 'omu&co')], true, 'redis-store')
    then:
      changes == 0
    when: "a lower version of it, forced"
      repo.updateFeatures([ling(id1, 3, 'kwong pastry')], true, 'redis-store')
    then:
      held() == 'kwong pastry'
      changes == 1
  }

  def "a full set from FeatureHub with a key twice (several API keys) takes the highest version, so the value doesn't flip on every poll"() {
    given:
      def changes = 0
      repo.getFeat('ling-orm').addListener({ changes++ } as FeatureListener)
      def set = [ling(id2, 9, 'kwong pastry'), ling(UUID.randomUUID(), 3, 'chago')]
    when:
      repo.updateFeatures(set, 'featurehub-edge')
    then:
      held() == 'kwong pastry'
      changes == 1
    when: "the next poll brings the same set"
      repo.updateFeatures(set, 'featurehub-edge')
    then:
      held() == 'kwong pastry'
      changes == 1
  }

  def "with the same version twice, the last of them"() {
    when:
      repo.updateFeatures([ling(id2, 9, 'kwong pastry'), ling(UUID.randomUUID(), 9, 'chago')], 'featurehub-edge')
    then:
      held() == 'chago'
  }

  def "a shared store's set with a key twice takes the last in the array, which is the one made again"() {
    given:
      def changes = 0
      repo.getFeat('ling-orm').addListener({ changes++ } as FeatureListener)
      def set = [ling(id1, 7, 'omu&co'), ling(id2, 1, 'kwong pastry')]
    when:
      repo.updateFeatures(set, true, 'redis-store')
      repo.updateFeatures(set, true, 'redis-store')
    then:
      held() == 'kwong pastry'
      changes == 1
  }
}
