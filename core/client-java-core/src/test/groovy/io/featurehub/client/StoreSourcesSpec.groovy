package io.featurehub.client

import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.ExecutorService

/**
 * feature-store.yaml 1.14.5 raw_feature_updates.which_are_stores: a source is a store's if its name ends in "-store",
 * an application's own store included. Every other source is FeatureHub, or stands for it.
 * Conformance own-store-is-a-store.
 */
class StoreSourcesSpec extends Specification {
  static final UUID id1 = UUID.fromString('00000000-0000-4000-8000-000000000001')

  ClientFeatureRepository repo = new ClientFeatureRepository([execute: { Runnable r -> r.run() }, isShutdown: { false }, shutdownNow: { -> [] }] as ExecutorService)

  static FeatureState feature(UUID id, String key, long version, String value) {
    new FeatureState().id(id).key(key).version(version).type(FeatureValueType.STRING).value(value).l(false)
  }

  def "which_are_stores: #source is #what"() {
    expect:
      ClientFeatureRepository.isStoreSource(source) == store
    where:
      source                | store
      'redis-store'         | true
      'local-yaml-store'    | true
      'local-session-store' | true
      'memcache-store'      | true
      'snapshot-store'      | true
      'kwong-pastry-store'  | true
      'omu&co-store'        | true
      'kwong-pastry'        | false
      'store'               | false
      'kwong-pastry-stored' | false
      'featurehub-edge'     | false
      null                  | false
      what = store ? 'a store' : 'FeatureHub, or stands for it'
  }

  def "own-store-is-a-store: the application's own store kwong-pastry-store brings a full set, and FeatureHub has not answered"() {
    when:
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co')], 'kwong-pastry-store')
    then: "its features are read, but they are not FeatureHub's answer"
      repo.getFeat('isaan').string == 'omu&co'
      !repo.sourceAnsweredContext()
    when: "a source of another name brings a set"
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co')], 'kwong-pastry')
    then: "that counts as FeatureHub"
      repo.sourceAnsweredContext()
  }

  def "own-store-is-a-store: after FeatureHub renamed id 1 to kohn-kaen, #source's copy under isaan #outcome"() {
    given:
      repo.updateFeatures([feature(id1, 'kohn-kaen', 1, 'omu&co')], 'featurehub-edge')
    when:
      repo.updateFeatures([feature(id1, 'isaan', 1, 'omu&co')], source)
    then:
      repo.getFeat('kohn-kaen').exists() == kept
      repo.getFeat('isaan').exists() == !kept
    where:
      source               | kept
      'kwong-pastry-store' | true
      'kwong-pastry'       | false
      outcome = kept ? 'is out of date, and changes nothing' : 'is FeatureHub renaming it back'
  }
}
