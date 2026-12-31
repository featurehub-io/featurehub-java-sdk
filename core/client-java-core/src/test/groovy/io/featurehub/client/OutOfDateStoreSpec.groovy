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


  def "a store's old copy of id 1 under isaan, the key it was renamed from and id 2 now has, as #how (#order): both stay as FeatureHub sent them"() {
    given: "FeatureHub renamed id 1 from isaan to kohn-kaen, and id 2 from chago to isaan"
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co'), feature(id2, 'isaan', 1, 'kwong pastry')], EDGE)
      resetTold()
    when: "the store has its copies from before"
      def old1 = feature(id1, 'isaan', 1, 'omu&co')
      def old2 = feature(id2, 'chago', 1, 'kwong pastry')
      def copies = order == 'id 1 first' ? [old1, old2] : [old2, old1]
      if (how == 'a full set') {
        repo.updateFeatures(copies, 'redis-store')
      } else {
        copies.each { repo.updateFeature(it, 'redis-store') }
      }
    then:
      repo.getFeat('kohn-kaen').string == 'omu&co'
      repo.getFeat('isaan').string == 'kwong pastry'
      !repo.getFeat('chago').exists()
      configurationChanged == 0
      oldTold == 0
      newTold == 0
    where:
      [how, order] << [['a full set', 'single features'], ['id 1 first', 'id 2 first']].combinations()
  }

  def "a store's old copy of id 1 alone under isaan, the key it was renamed from and id 2 now has, changes nothing"() {
    given:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co'), feature(id2, 'isaan', 1, 'kwong pastry')], EDGE)
      resetTold()
    when:
      repo.updateFeature(feature(id1, 'isaan', 1, 'omu&co'), 'redis-store')
    then:
      repo.getFeat('kohn-kaen').string == 'omu&co'
      repo.getFeat('isaan').string == 'kwong pastry'
      oldTold == 0
      newTold == 0
  }

  def "out_of_date_store.key_held_twice: the store has id 1 newer under kohn-kaen and id 2's old copy under kohn-kaen too (#order): kohn-kaen is id 1's newer value, and chago keeps id 2's"() {
    given: "FeatureHub renamed id 1 from isaan to kohn-kaen, and id 2 from kohn-kaen to chago, with no new version"
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co'), feature(id2, 'chago', 1, 'kwong pastry')], EDGE)
      def chagoTold = 0
      repo.getFeat('chago').addListener({ chagoTold++ } as FeatureListener)
      resetTold()
    when: "another process wrote a newer id 1, and the store still has id 2's copy from before the rename"
      def newer1 = feature(id1, 'kohn-kaen', 2, 'always wonder')
      def old2 = feature(id2, 'kohn-kaen', 1, 'kwong pastry')
      repo.updateFeatures(order == 'id 1 first' ? [newer1, old2] : [old2, newer1], 'redis-store')
    then:
      repo.getFeat('kohn-kaen').string == 'always wonder'
      repo.getFeat('kohn-kaen').id == id1.toString()
      repo.getFeat('kohn-kaen').feature.fs.version == 2
      repo.getFeat('chago').string == 'kwong pastry'
      repo.getFeat('chago').id == id2.toString()
      newTold == 1
      chagoTold == 0
    where:
      order << ['id 1 first', 'id 2 first']
  }

  def "out_of_date_store.key_in_use: FeatureHub has id 1 at version 2 under kohn-kaen, and the store's set has its version 1 under isaan and id 2 under kohn-kaen at version #version, #order: the kept feature stays"() {
    given:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 2, 'omu&co')], EDGE)
      resetTold()
    when:
      def outOfDate = feature(id1, 'isaan', 1, 'keep silent')
      def other = feature(id2, 'kohn-kaen', version, 'juad')
      repo.updateFeatures(order == 'kept first' ? [outOfDate, other] : [other, outOfDate], 'redis-store')
    then:
      repo.getFeat('kohn-kaen').string == 'omu&co'
      repo.getFeat('kohn-kaen').id == id1.toString()
      repo.getFeat('kohn-kaen').feature.fs.version == 2
      !repo.getFeat('isaan').exists()
      configurationChanged == 0
      newTold == 0
      oldTold == 0
    where:
      [version, order] << [[1, 5], ['kept first', 'kept last']].combinations()
  }

  def "renamed-feature-store: 3 features held, and every store set of them over 4 keys, at every version up to the one held, in every order, changes nothing"() {
    given:
      def ids = [id1, id2, UUID.fromString('00000000-0000-4000-8000-000000000003')]
      def keys = ['ling', 'orm', 'chago', 'fiona']
      def held = [feature(ids[0], 'ling', 2, 'tofu'), feature(ids[1], 'orm', 2, 'char-siu'),
                  feature(ids[2], 'chago', 2, 'juad')]
      // each feature's copy in the store: the one held, or an out of date one under another key, at version 1 or 2
      def copies = (0..2).collect { i ->
        [held[i]] + keys.findAll { it != held[i].key }.collectMany { k ->
          (1..2).collect { v -> feature(ids[i], k, v, "old ${held[i].value} ${k} ${v}".toString()) }
        }
      }
      def wrong = []
      def failures = 0
      def tried = 0
    when:
      copies[0].each { a -> copies[1].each { b -> copies[2].each { c ->
        [a, b, c].permutations().each { set ->
          tried++
          def r = new ClientFeatureRepository([execute: { Runnable x -> x.run() }, isShutdown: { false },
                                               shutdownNow: { -> [] }] as ExecutorService)
          r.updateFeatures(held.collect { feature(UUID.fromString(it.id.toString()), it.key, it.version, it.value as String) }, EDGE)
          def told = 0
          r.registerNewFeatureStateAvailable({ told++ })
          keys.each { k -> r.getFeat(k).addListener({ told++ } as FeatureListener) }
          r.updateFeatures(set.collect { feature(it.id, it.key, it.version, it.value as String) }, 'redis-store')
          def ok = told == 0 && held.every { h ->
            r.getFeat(h.key).exists() && r.getFeat(h.key).id == h.id.toString() &&
              r.getFeat(h.key).feature.fs.version == h.version && r.getFeat(h.key).string == h.value
          } && !r.getFeat('fiona').exists()
          if (!ok) {
            failures++
            if (wrong.size() < 5) {
              wrong << set.collect { "${it.id.toString()[-1]}:${it.key}@${it.version}" }.join(', ')
            }
          }
        }
      } } }
    then:
      tried == 343 * 6
      wrong == []
      failures == 0
  }
}
