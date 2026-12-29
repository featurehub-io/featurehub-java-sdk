package io.featurehub.client

import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.ExecutorService

/**
 * featurehub-protocol.yaml 1.21.1 repository.out_of_date_store (rule, key_in_use, context_change, otherwise) and
 * feature-store.yaml repository_rules store-does-not-undo-renames: conformance renamed-feature-store.
 */
class OutOfDateStoreSpec extends Specification {
  static final UUID id1 = UUID.fromString('00000000-0000-4000-8000-000000000001')
  static final UUID id2 = UUID.fromString('00000000-0000-4000-8000-000000000002')
  static final String EDGE = 'featurehub-edge'

  ClientFeatureRepository repo = new ClientFeatureRepository([execute: { Runnable r -> r.run() }, isShutdown: { false }, shutdownNow: { -> [] }] as ExecutorService)
  int configurationChanged = 0
  int oldTold = 0
  int newTold = 0

  def setup() {
    repo.registerNewFeatureStateAvailable({ configurationChanged++ })
    repo.getFeat('isaan').addListener({ oldTold++ } as FeatureListener)
    repo.getFeat('kohn-kaen').addListener({ newTold++ } as FeatureListener)
  }

  static FeatureState feature(UUID id, String key, long version, String value, FeatureValueType type = FeatureValueType.STRING) {
    new FeatureState().id(id).key(key).version(version).type(type).value(value).l(false)
  }

  def resetTold() {
    configurationChanged = 0
    oldTold = 0
    newTold = 0
  }

  def "renamed-feature-store: after FeatureHub renamed id 1 to kohn-kaen, the #store's copy with the old key, as a #how, changes nothing"() {
    given:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co')], EDGE)
      resetTold()
    when:
      apply(repo, feature(id1, 'isaan', 1, 'omu&co'), store)
    then:
      repo.getFeat('kohn-kaen').string == 'omu&co'
      !repo.getFeat('isaan').exists()
      configurationChanged == 0
      oldTold == 0
      newTold == 0
      repo.readiness == Readiness.Ready
    when: "the store then has a newer version, renamed again"
      apply(repo, feature(id1, 'kohn-kaen-newer', 2, 'kwong pastry'), store)
    then:
      repo.getFeat('kohn-kaen-newer').string == 'kwong pastry'
      !repo.getFeat('kohn-kaen').exists()
      !repo.getFeat('isaan').exists()
      newTold == 1
    where:
      how             | store              | apply
      'full set'      | 'redis-store'      | { ClientFeatureRepository r, FeatureState f, String s -> r.updateFeatures([f], s) }
      'single update' | 'redis-store'      | { ClientFeatureRepository r, FeatureState f, String s -> r.updateFeature(f, s) }
      'full set'      | 'local-session-store' | { ClientFeatureRepository r, FeatureState f, String s -> r.updateFeatures([f], s) }
      'full set'      | 'snapshot-store'   | { ClientFeatureRepository r, FeatureState f, String s -> r.updateFeatures([f], s) }
  }

  def "renamed-feature-store: the store's copy at the same version with another type, as a #how, leaves the type held"() {
    given:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'true', FeatureValueType.BOOLEAN)], EDGE)
      resetTold()
    when:
      apply(repo, feature(id1, 'kohn-kaen', 1, 'omu&co'))
    then:
      repo.getFeat('kohn-kaen').type == FeatureValueType.BOOLEAN
      repo.getFeat('kohn-kaen').flag
      configurationChanged == 0
      newTold == 0
    where:
      how             | apply
      'full set'      | { ClientFeatureRepository r, FeatureState f -> r.updateFeatures([f], 'redis-store') }
      'single update' | { ClientFeatureRepository r, FeatureState f -> r.updateFeature(f, 'redis-store') }
  }

  def "out_of_date_store.otherwise: with the store's features first, FeatureHub's full set renames them"() {
    given:
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co')], 'redis-store')
    when:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co')], EDGE)
    then:
      repo.getFeat('kohn-kaen').string == 'omu&co'
      !repo.getFeat('isaan').exists()
  }

  def "out_of_date_store.key_in_use: the store's set also has id 2 under kohn-kaen at version #version, #order: the kept feature stays"() {
    given:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co')], EDGE)
      resetTold()
    when:
      def outOfDate = feature(id1, 'isaan', 1, 'omu&co')
      def other = feature(id2, 'kohn-kaen', version, 'juad')
      repo.updateFeatures(order == 'kept first' ? [outOfDate, other] : [other, outOfDate], 'redis-store')
    then:
      repo.getFeat('kohn-kaen').string == 'omu&co'
      repo.getFeat('kohn-kaen').id == id1.toString()
      !repo.getFeat('isaan').exists()
      configurationChanged == 0
      newTold == 0
      oldTold == 0
    where:
      version | order
      1       | 'kept first'
      1       | 'kept last'
      5       | 'kept first'
      5       | 'kept last'
  }

  def "out_of_date_store.context_change: after ling's plan changes, the store's copy for the paid plan is used"() {
    given: "FeatureHub's set for the free plan has renamed id 1 to kohn-kaen"
      repo.currentContext('plan=free')
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'free plan')], EDGE)
    when: "the plan changes to paid, and a store has the paid plan's features"
      repo.currentContext('plan=paid')
      repo.contextChanging()
      repo.updateFeatures([feature(id1, 'isaan', 1, 'paid plan')], 'local-session-store')
    then: "the free plan's value is under neither key"
      repo.getFeat('isaan').string == 'paid plan'
      !repo.getFeat('kohn-kaen').exists()
    when: "FeatureHub's set for the paid plan renames it again, and the store's out of date copy comes back"
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'paid plan')], EDGE)
      repo.updateFeatures([feature(id1, 'isaan', 1, 'paid plan')], 'local-session-store')
    then:
      repo.getFeat('kohn-kaen').string == 'paid plan'
      !repo.getFeat('isaan').exists()
  }

  def "out_of_date_store.otherwise: read-only mode's shared store is the source, so its set applies whatever it held"() {
    given:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co')], true, 'redis-store')
    when:
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co')], true, 'redis-store')
    then:
      repo.getFeat('isaan').string == 'omu&co'
      !repo.getFeat('kohn-kaen').exists()
  }

  def "store-set-with-nothing-valid: a #store set of #what is unreadable, so it is not applied and the features stay"() {
    given:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co')], EDGE)
      resetTold()
    when:
      def loaded = repo.updateFeaturesFromStore(Mock(RawUpdateFeatureListener), { long sent -> entries } as java.util.function.LongFunction, store)
      repo.updateFeatures(entries, store)
    then:
      !loaded
      repo.getFeat('kohn-kaen').string == 'omu&co'
      configurationChanged == 0
      newTold == 0
      repo.readiness == Readiness.Ready
    where:
      store               | what          | entries
      'redis-store'       | '[{}]'        | [new FeatureState()]
      'redis-store'       | '[null]'      | [null]
      'local-session-store' | 'a key alone' | [new FeatureState().key('isaan')]
  }

  def "store-set-with-nothing-valid: a stored [] is an empty set, and a valid feature beside an invalid one is applied"() {
    given:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co')], 'redis-store')
    when:
      repo.updateFeatures([new FeatureState(), feature(id2, 'isaan', 1, 'tofu')], 'redis-store')
    then:
      repo.getFeat('isaan').string == 'tofu'
      !repo.getFeat('kohn-kaen').exists()
    when:
      repo.updateFeatures([], 'redis-store')
    then:
      !repo.getFeat('isaan').exists()
  }

  def "renamed_feature: a store's set with #what is rejected, and the feature stays under the key it is held with"() {
    given:
      repo.updateFeatures(held, EDGE)
      resetTold()
    when:
      repo.updateFeatures(stored, 'redis-store')
    then:
      repo.getFeat(key).string == 'omu&co'
      repo.getFeat(key).id == id1.toString()
      configurationChanged == 0
      oldTold == 0
      newTold == 0
    where:
      what                                   | key         | held | stored
      'an older version from before a rename' | 'kohn-kaen' | [feature(id1, 'kohn-kaen', 5, 'omu&co')] | [feature(id1, 'isaan', 4, 'omu&co')]
      'a key a newer feature has'            | 'isaan'     | [feature(id1, 'isaan', 1, 'omu&co'), feature(id2, 'kohn-kaen', 4, 'juad')] | [feature(id1, 'kohn-kaen', 2, 'omu&co')]
  }

}
