package io.featurehub.sdk.redis

import io.featurehub.client.ClientFeatureRepository
import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.EdgeService
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.FeatureReceiver
import io.featurehub.client.FeatureSetSha
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.client.Readiness
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.function.Function
import java.util.function.Supplier

/**
 * featurehub-protocol.yaml 1.28.9 transport.replaced_connection.stores (conformance replaced-connection-starts-afresh):
 * a store works again once its connection has been replaced. Java keeps it attached while the connection is stopped:
 * it writes what the new connection brings, and gives the repository what another process stores. A client
 * evaluated key, as a store is never used with a server evaluated one.
 */
class StoreAfterReplacedConnectionSpec extends Specification {
  static class FakeRedis implements RedisStoreAdapter {
    Map<String, String> values = [:]

    @Override String get(String key) { values[key] }
    @Override void set(String key, String value) { values[key] = value }
    @Override String[] readTogether(String dataKey, String shaKey) { [values[dataKey], values[shaKey]] as String[] }

    @Override
    boolean watchedUpdate(String dataKey, String shaKey, Function<String[], String[]> computeNew) {
      def result = computeNew.apply([values[dataKey], values[shaKey]] as String[])
      if (result != null) {
        values[dataKey] = result[0]
        values[shaKey] = result[1]
      }
      return true
    }
  }

  // an application's own transport: what it brings goes to the repository through its receiver
  static class OwnTransport implements EdgeService {
    final InternalFeatureRepository repository
    volatile FeatureReceiver receiver

    OwnTransport(InternalFeatureRepository repository) { this.repository = repository }

    @Override
    Future<Readiness> contextChange(String newHeader, String contextSha) {
      receiver = repository.receiverFor(newHeader)
      CompletableFuture.completedFuture(repository.readiness)
    }

    @Override boolean isClientEvaluation() { true }
    @Override boolean isStopped() { false }
    @Override void close() {}
    @Override FeatureHubConfig getConfig() { null }
    @Override Future<Readiness> poll() { CompletableFuture.completedFuture(repository.readiness) }
    @Override long currentInterval() { 0 }
  }

  static final UUID envId = UUID.fromString('a1b2c3d4-0000-4000-8000-000000000001')
  static final UUID lingId = UUID.fromString('00000000-0000-4000-8000-00000000000a')
  static final UUID tofuId = UUID.fromString('00000000-0000-4000-8000-00000000000b')

  def mapper = new Jackson2ObjectMapper()
  FakeRedis redis = new FakeRedis()
  ClientFeatureRepository repo = new ClientFeatureRepository(
    [execute: { Runnable r -> r.run() }, isShutdown: { false }, shutdownNow: { -> [] }] as ExecutorService)
  List<OwnTransport> made = []
  EdgeFeatureHubConfig config
  RedisSessionStore store
  ScheduledExecutorService scheduler = Mock()

  def setup() {
    config = new EdgeFeatureHubConfig('http://edge.omu.co', "default/${envId}/ling*orm-client-key".toString())
    config.setRepository(repo)
    config.setEdgeService({ def t = new OwnTransport(repo); made << t; t } as Supplier<EdgeService>)
    store = new RedisSessionStore(redis, config, RedisSessionStoreOptions.builder().backoffTimeoutMs(0).build()) {
      @Override ScheduledExecutorService buildScheduler() { scheduler }
      @Override Executor buildWriter() { { Runnable r -> r.run() } as Executor }
    }
  }

  def cleanup() {
    config.close()
  }

  static FeatureState feature(UUID id, String key, long version, String value) {
    new FeatureState().id(id).key(key).version(version).l(false).type(FeatureValueType.STRING).value(value)
  }

  Map<String, Long> storedVersions() {
    mapper.readFeatureStates(redis.values["featurehub_${envId}".toString()]).collectEntries { [(it.key): it.version] }
  }

  def "the store writes what the new connection brings, and gives the repository what another process then stores (#how)"() {
    given: "the first connection's features are stored, and it is stopped"
      config.init()
      made.last().receiver.updateFeatures([feature(lingId, 'ling', 1, 'isaan')], 'featurehub-edge')
      assert storedVersions() == [ling: 1L]
      how == '403' ? made.last().receiver.notify(SSEResultState.FAILURE, 'own')
        : made.last().receiver.markEnvironmentStale()
    when: "it is replaced, and the new connection brings a newer ling"
      config.closeEdge()
      config.init()
      made.last().receiver.updateFeatures([feature(lingId, 'ling', 2, 'kohn kaen')], 'featurehub-edge')
    then: "the store has it"
      made.size() == 2
      storedVersions() == [ling: 2L]
      config.readiness == Readiness.Ready
    when: "another process stores tofu, and the store refreshes"
      def others = [feature(lingId, 'ling', 2, 'kohn kaen'), feature(tofuId, 'tofu', 1, 'char-siu')]
      redis.values["featurehub_${envId}".toString()] = mapper.writeValueAsString(others)
      redis.values["featurehub_${envId}_sha".toString()] = FeatureSetSha.sha(others)
      store.refreshIfChanged()
    then: "the repository has tofu"
      repo.getFeat('tofu').string == 'char-siu'
      repo.getFeat('ling').string == 'kohn kaen'
    where:
      how << ['403', 'edge.stale']
  }
}
