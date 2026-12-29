package io.featurehub.client

import io.featurehub.sse.model.FeatureRolloutStrategy
import io.featurehub.sse.model.FeatureRolloutStrategyAttribute
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.RolloutStrategyAttributeConditional
import io.featurehub.sse.model.RolloutStrategyFieldType
import spock.lang.Specification

import java.util.concurrent.ExecutorService

/**
 * featurehub-protocol.yaml 1.13.1: repository.update_rule (strategies), repository.feature_changes,
 * repository.renamed_feature and repository.notifications.deleteFeature (conformance strategies-only-change,
 * id-only-change, renamed-feature, renamed-feature-late-update and late-delete).
 */
class RenamedAndStrategiesSpec extends Specification {
  static final UUID id1 = UUID.fromString('00000000-0000-4000-8000-000000000001')
  static final UUID id2 = UUID.fromString('00000000-0000-4000-8000-000000000002')
  static final UUID id5 = UUID.fromString('00000000-0000-4000-8000-000000000005')

  ClientFeatureRepository repo = newRepo()
  int configurationChanged = 0

  def setup() {
    repo.registerNewFeatureStateAvailable({ configurationChanged++ })
  }

  static ClientFeatureRepository newRepo() {
    new ClientFeatureRepository([execute: { Runnable r -> r.run() }, isShutdown: { false }, shutdownNow: { -> [] }] as ExecutorService)
  }

  static FeatureState feature(UUID id, String key, long version, String value, List<FeatureRolloutStrategy> strategies = null) {
    new FeatureState().id(id).key(key).version(version).type(FeatureValueType.STRING).value(value).l(false).strategies(strategies)
  }

  static FeatureRolloutStrategy forUser(String user) {
    new FeatureRolloutStrategy().id('uni').value('char-siu').attributes([
      new FeatureRolloutStrategyAttribute().conditional(RolloutStrategyAttributeConditional.EQUALS)
        .type(RolloutStrategyFieldType.STRING).fieldName(BaseClientContext.USER_KEY).values([user])])
  }

  ClientContext user(String key) {
    new BaseClientContext(repo, Mock(EdgeService)).userKey(key)
  }

  def "strategies-only-change: a #how with another strategy at the same version replaces the one held, and is told once"() {
    given:
      repo.updateFeatures([feature(id1, 'chago', 3, 'tofu', [forUser('orm')])], 'featurehub-edge')
      def ling = user('ling')
      def told = 0
      ling.feature('chago').addListener({ told++ } as FeatureListener)
      configurationChanged = 0
    expect:
      ling.feature('chago').string == 'tofu'
    when:
      apply(repo, feature(id1, 'chago', 3, 'tofu', [forUser('ling')]))
    then:
      ling.feature('chago').string == 'char-siu'
      user('orm').feature('chago').string == 'tofu'
      configurationChanged == 1
      told == 1
    when: "the same again, decoded afresh"
      apply(repo, feature(id1, 'chago', 3, 'tofu', [forUser('ling')]))
    then:
      configurationChanged == 1
      told == 1
    where:
      how            | apply
      'full set'     | { ClientFeatureRepository r, FeatureState f -> r.updateFeatures([f], 'featurehub-edge') }
      'single update' | { ClientFeatureRepository r, FeatureState f -> r.updateFeature(f, 'featurehub-edge') }
  }

  def "update_rule: absent, null and empty strategies are all none"() {
    given:
      repo.updateFeatures([feature(id1, 'chago', 3, 'tofu', null)], 'featurehub-edge')
      configurationChanged = 0
    when:
      repo.updateFeatures([feature(id1, 'chago', 3, 'tofu', [])], 'featurehub-edge')
      repo.updateFeature(feature(id1, 'chago', 3, 'tofu', []), 'featurehub-edge')
    then:
      configurationChanged == 0
  }

  def "id-only-change: a full set with another id and nothing else different tells a listener whose percentage falls on the other side"() {
    given: "a 50% rollout, and a user it gives one value with id 1 and the other with id 2"
      def rollout = { UUID id -> feature(id, 'ling-orm', 1, 'keep silent', [new FeatureRolloutStrategy().id('half').percentage(500_000).value('always wonder')]) }
      def candidates = ['ling', 'orm', 'kwong', 'kornaphat', 'sirilak', 'ormkorn', 'fiona', 'uni', 'tofu', 'juad'] + (1..200).collect { "fwend-$it".toString() }
      def other = newRepo()
      other.updateFeatures([rollout(id2)], 'featurehub-edge')
      repo.updateFeatures([rollout(id1)], 'featurehub-edge')
      def chosen = candidates.find { u ->
        new BaseClientContext(repo, Mock(EdgeService)).userKey(u).feature('ling-orm').string !=
          new BaseClientContext(other, Mock(EdgeService)).userKey(u).feature('ling-orm').string }
      assert chosen != null
      def ctx = user(chosen)
      def before = ctx.feature('ling-orm').string
      def read = []
      ctx.feature('ling-orm').addListener({ read << it.string } as FeatureListener)
    when:
      repo.updateFeatures([rollout(id2)], 'featurehub-edge')
    then:
      read.size() == 1
      read[0] != before
      ctx.feature('ling-orm').string != before
  }

  def "renamed-feature: id 1 coming with key new at version #version, as a #how, moves it, and both listeners are told once"() {
    given: "code has asked for both keys, and listens to both"
      def old = repo.getFeat('isaan')
      def renamed = repo.getFeat('kohn-kaen')
      def oldTold = 0, newTold = 0
      old.addListener({ oldTold++ } as FeatureListener)
      renamed.addListener({ newTold++ } as FeatureListener)
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co')], 'featurehub-edge')
      oldTold = 0
      newTold = 0
    when:
      apply(repo, feature(id1, 'kohn-kaen', version, 'omu&co'))
    then:
      repo.getFeat('kohn-kaen').string == 'omu&co'
      renamed.string == 'omu&co'
      !repo.getFeat('isaan').exists()
      !old.exists()
      oldTold == 1
      newTold == 1
    when: "a delete of id 1 with either key"
      repo.deleteFeature(new FeatureState().id(id1).key(deleteKey), 'streaming')
    then:
      !repo.getFeat('kohn-kaen').exists()
      !repo.getFeat('isaan').exists()
    where:
      how             | version | deleteKey   | apply
      'full set'      | 2       | 'isaan'     | { ClientFeatureRepository r, FeatureState f -> r.updateFeatures([f], 'featurehub-edge') }
      'full set'      | 2       | 'kohn-kaen' | { ClientFeatureRepository r, FeatureState f -> r.updateFeatures([f], 'featurehub-edge') }
      'single update' | 2       | 'isaan'     | { ClientFeatureRepository r, FeatureState f -> r.updateFeature(f, 'featurehub-edge') }
      'single update' | 2       | 'kohn-kaen' | { ClientFeatureRepository r, FeatureState f -> r.updateFeature(f, 'featurehub-edge') }
      'full set'      | 1       | 'isaan'     | { ClientFeatureRepository r, FeatureState f -> r.updateFeatures([f], 'featurehub-edge') }
      'single update' | 1       | 'kohn-kaen' | { ClientFeatureRepository r, FeatureState f -> r.updateFeature(f, 'featurehub-edge') }
  }

  def "renamed-feature-late-update: a single update from before the rename, at a lower version, changes nothing"() {
    given:
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co')], 'featurehub-edge')
      repo.updateFeature(feature(id1, 'kohn-kaen', 2, 'kwong pastry'), 'featurehub-edge')
    when:
      repo.updateFeature(feature(id1, 'isaan', 1, 'omu&co'), 'featurehub-edge')
    then:
      !repo.getFeat('isaan').exists()
      repo.getFeat('kohn-kaen').string == 'kwong pastry'
  }

  def "renamed_feature.new_key_in_use: a single feature the other feature's update rule rejects changes neither key"() {
    given:
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co'), feature(id5, 'kohn-kaen', 4, 'juad')], 'featurehub-edge')
    when:
      repo.updateFeature(feature(id1, 'kohn-kaen', 2, 'kwong pastry'), 'featurehub-edge')
    then:
      repo.getFeat('isaan').string == 'omu&co'
      repo.getFeat('kohn-kaen').string == 'juad'
    when: "from FeatureHub's full set, the other feature has gone"
      repo.updateFeatures([feature(id1, 'kohn-kaen', 2, 'kwong pastry')], 'featurehub-edge')
    then:
      !repo.getFeat('isaan').exists()
      repo.getFeat('kohn-kaen').string == 'kwong pastry'
    when: "and a late delete of the other one's id leaves it"
      repo.deleteFeature(new FeatureState().id(id5).key('kohn-kaen'), 'streaming')
    then:
      repo.getFeat('kohn-kaen').string == 'kwong pastry'
  }

  def "renamed_feature: a full set holding the old key with another feature gives it that one"() {
    given:
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co')], 'featurehub-edge')
    when:
      repo.updateFeatures(order == 'renamed first' ?
        [feature(id1, 'kohn-kaen', 1, 'omu&co'), feature(id2, 'isaan', 1, 'chago')] :
        [feature(id2, 'isaan', 1, 'chago'), feature(id1, 'kohn-kaen', 1, 'omu&co')], 'featurehub-edge')
    then:
      repo.getFeat('isaan').string == 'chago'
      repo.getFeat('kohn-kaen').string == 'omu&co'
    when:
      repo.deleteFeature(new FeatureState().id(id1).key('isaan'), 'streaming')
    then:
      repo.getFeat('isaan').string == 'chago'
      !repo.getFeat('kohn-kaen').exists()
    where:
      order << ['renamed first', 'renamed last']
  }

  def "renamed_feature: a full set that swaps two keys keeps both ids, and a delete of either removes only its own"() {
    given:
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co'), feature(id2, 'kohn-kaen', 1, 'chago')], 'featurehub-edge')
    when:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co'), feature(id2, 'isaan', 1, 'chago')], 'featurehub-edge')
    then:
      repo.getFeat('kohn-kaen').string == 'omu&co'
      repo.getFeat('isaan').string == 'chago'
    when:
      repo.deleteFeature(new FeatureState().id(id1).key('kohn-kaen'), 'streaming')
    then:
      !repo.getFeat('kohn-kaen').exists()
      repo.getFeat('isaan').string == 'chago'
    when:
      repo.deleteFeature(new FeatureState().id(id2).key('isaan'), 'streaming')
    then:
      !repo.getFeat('isaan').exists()
  }

  def "late-delete: holding id 1, which is #gone, then id 2 with the same key, a late delete of id 1 leaves id 2"() {
    given:
      repo.updateFeatures([feature(id1, 'ling-orm', 1, 'omu&co'), feature(id5, 'fiona', 1, 'uni')], 'featurehub-edge')
      remove(repo)
      repo.updateFeature(feature(id2, 'ling-orm', 1, 'kwong pastry'), 'featurehub-edge')
    expect:
      repo.getFeat('ling-orm').string == 'kwong pastry'
    when:
      repo.deleteFeature(new FeatureState().id(id1).key('ling-orm').version(9), 'streaming')
    then:
      repo.getFeat('ling-orm').string == 'kwong pastry'
    where:
      gone                   | remove
      'deleted'              | { ClientFeatureRepository r -> r.deleteFeature(new FeatureState().id(id1).key('ling-orm'), 'streaming') }
      'left out of a set'    | { ClientFeatureRepository r -> r.updateFeatures([feature(id5, 'fiona', 1, 'uni')], 'featurehub-edge') }
      'replaced in a set'    | { ClientFeatureRepository r -> r.updateFeatures([feature(id2, 'ling-orm', 1, 'kwong pastry'), feature(id5, 'fiona', 1, 'uni')], 'featurehub-edge') }
      'renamed'              | { ClientFeatureRepository r -> r.updateFeature(feature(id1, 'isaan', 1, 'omu&co'), 'featurehub-edge') }
  }

  def "renamed_feature.code_holding_the_keys: a handle and a listener taken before #what have the feature its key is given"() {
    given: "code holds isaan, and listens to it"
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co'), feature(id2, 'kohn-kaen', 1, 'chago')], 'featurehub-edge')
      def isaan = repo.getFeat('isaan')
      def kohnKaen = repo.getFeat('kohn-kaen')
      def isaanRead = [], kohnKaenRead = []
      isaan.addListener({ isaanRead << it.string } as FeatureListener)
      kohnKaen.addListener({ kohnKaenRead << it.string } as FeatureListener)
    when:
      sets.each { repo.updateFeatures(it, 'featurehub-edge') }
    then:
      isaan.string == expectedIsaan
      isaanRead.last() == expectedIsaan
      kohnKaen.string == expectedKohnKaen
      repo.getFeat('isaan').string == expectedIsaan
    when: "the feature that has the key isaan now is updated"
      isaanRead.clear()
      kohnKaenRead.clear()
      repo.updateFeature(feature(isaanId, 'isaan', 7, 'kwong pastry'), 'featurehub-edge')
    then:
      isaan.string == 'kwong pastry'
      isaanRead == ['kwong pastry']
      kohnKaenRead == []
    where:
      what                                  | isaanId | expectedIsaan | expectedKohnKaen | sets
      'its key is given to another, after'  | id5     | 'uni'         | 'chago'          | [[feature(id1, 'isaan-old', 1, 'omu&co'), feature(id2, 'kohn-kaen', 1, 'chago'), feature(id5, 'isaan', 1, 'uni')]]
      'its key is given to another, before' | id5     | 'uni'         | 'chago'          | [[feature(id5, 'isaan', 1, 'uni'), feature(id2, 'kohn-kaen', 1, 'chago'), feature(id1, 'isaan-old', 1, 'omu&co')]]
      'its key is given out by a later set' | id5     | 'uni'         | null             | [[feature(id1, 'isaan-old', 1, 'omu&co')], [feature(id1, 'isaan-old', 1, 'omu&co'), feature(id5, 'isaan', 1, 'uni')]]
      'it is renamed and renamed back'      | id1     | 'omu&co'      | 'chago'          | [[feature(id1, 'isaan-old', 1, 'omu&co'), feature(id2, 'kohn-kaen', 1, 'chago')], [feature(id1, 'isaan', 1, 'omu&co'), feature(id2, 'kohn-kaen', 1, 'chago')]]
      'two keys are swapped'                | id2     | 'chago'       | 'omu&co'         | [[feature(id1, 'kohn-kaen', 1, 'omu&co'), feature(id2, 'isaan', 1, 'chago')]]
  }

}
