package io.featurehub.sdk.redis

import io.featurehub.client.ClientFeatureRepository
import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.EdgeService
import io.featurehub.client.FeatureSetSha
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/**
 * featurehub-protocol.yaml 1.28.12 repository.connection_events.no_locks: the Redis store gives the repository features
 * without holding its own lock while a listener is told of them. With an executor that runs listeners on the caller's
 * thread, a listener that waits for another thread refreshing the store waited for good (Python had this).
 */
class StoreListenerLocksSpec extends Specification {
  static final UUID envId = UUID.fromString('a1b2c3d4-0000-4000-8000-000000000001')
  static final UUID lingId = UUID.fromString('00000000-0000-4000-8000-00000000000a')
  static final UUID tofuId = UUID.fromString('00000000-0000-4000-8000-00000000000b')

  def mapper = new Jackson2ObjectMapper()
  StoreAfterReplacedConnectionSpec.FakeRedis redis = new StoreAfterReplacedConnectionSpec.FakeRedis()
  ScheduledExecutorService scheduler = Mock()
  EdgeFeatureHubConfig config

  def cleanup() {
    config?.close()
  }

  void inRedis(List<FeatureState> features) {
    redis.values["featurehub_${envId}".toString()] = mapper.writeValueAsString(features)
    redis.values["featurehub_${envId}_sha".toString()] = FeatureSetSha.sha(features)
  }

  static FeatureState feature(UUID id, String key, long version, String value) {
    new FeatureState().id(id).key(key).version(version).l(false).type(FeatureValueType.STRING).value(value)
  }

  def "a listener told of the features a refresh brings can wait for another thread that refreshes the store"() {
    given: "a repository that tells its listeners on the caller's thread"
      def repo = new ClientFeatureRepository(
        [execute: { Runnable r -> r.run() }, isShutdown: { false }, shutdownNow: { -> [] }] as ExecutorService)
      config = new EdgeFeatureHubConfig('http://edge.omu.co', "default/${envId}/ling*orm-client-key".toString())
      config.setRepository(repo)
      config.setEdgeService({ Mock(EdgeService) } as Supplier<EdgeService>)
      inRedis([feature(lingId, 'ling', 1, 'isaan')])
      def store = new RedisSessionStore(redis, config, RedisSessionStoreOptions.builder().backoffTimeoutMs(0).build()) {
        @Override ScheduledExecutorService buildScheduler() { scheduler }
        @Override Executor buildWriter() { { Runnable r -> r.run() } as Executor }
      }
      def finishedWhileWaiting = null
      def listened = new CountDownLatch(1)
      repo.registerNewFeatureStateAvailable({
        if (finishedWhileWaiting == null && repo.getFeat('tofu').exists()) {
          def other = Thread.start { store.refreshIfChanged() }
          other.join(1000)
          finishedWhileWaiting = !other.alive
          listened.countDown()
        }
      })
    when: "another process stores tofu, and the store refreshes"
      inRedis([feature(lingId, 'ling', 1, 'isaan'), feature(tofuId, 'tofu', 1, 'char-siu')])
      store.refreshIfChanged()
      listened.await(5, TimeUnit.SECONDS)
    then: "the other thread's refresh did not wait for the listener"
      finishedWhileWaiting
      repo.getFeat('tofu').string == 'char-siu'
  }
}
