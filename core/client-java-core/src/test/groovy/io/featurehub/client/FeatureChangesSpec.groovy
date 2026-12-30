package io.featurehub.client

import io.featurehub.sse.model.FeatureRolloutStrategy
import io.featurehub.sse.model.FeatureState as SseFeature
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.ExecutorService

/** featurehub-protocol.yaml repository.notifications */
class FeatureChangesSpec extends Specification {
  def repo = new ClientFeatureRepository([
    execute: { Runnable r -> r.run() }, isShutdown: { false }, shutdownNow: { -> [] }] as ExecutorService)
  UUID id = UUID.randomUUID()

  private SseFeature pastry(long version, boolean locked = false) {
    new SseFeature().id(id).key('kwong-pastry').version(version).type(FeatureValueType.STRING).value('mango').l(locked)
  }

  def "a feature's listener is told when its lock changes, and not when nothing did"() {
    given:
      def locks = []
      repo.updateFeatures([pastry(1)], 'polling')
      repo.getFeat('kwong-pastry').addListener({ locks << it.locked } as FeatureListener)
    when:
      repo.updateFeature(pastry(2, true), 'polling')
      repo.updateFeature(pastry(3, true), 'polling')
      repo.updateFeature(pastry(4, false), 'polling')
    then:
      locks == [true, false]
  }

  def "a delete with only the feature's id removes it, and the stores are told"() {
    given:
      def store = Mock(RawUpdateFeatureListener)
      repo.updateFeatures([pastry(1)], 'polling')
      repo.registerRawUpdateFeatureListener(store)
      def delete = new SseFeature().id(id)
    when:
      repo.deleteFeature(delete, 'streaming')
    then:
      !repo.getFeat('kwong-pastry').exists()
      1 * store.deleteFeature(delete, 'streaming')
  }

  def "a feature without an id is evaluated, strategies included"() {
    given:
      repo.updateFeatures([new SseFeature().key('chago').version(1).type(FeatureValueType.STRING).value('tofu')
        .strategies([new FeatureRolloutStrategy().id('uni').percentage(1_000_000).value('char-siu')])], 'polling')
      def ctx = new BaseClientContext(repo, Mock(EdgeService)).userKey('orm')
    expect:
      ctx.feature('chago').string == 'char-siu'
      repo.getFeat('chago').id == ''
  }
}
