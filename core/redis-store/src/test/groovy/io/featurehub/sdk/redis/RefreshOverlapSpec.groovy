package io.featurehub.sdk.redis

import io.featurehub.client.ClientFeatureRepository
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.FeatureSetSha
import io.featurehub.client.RawUpdateFeatureListener
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.function.LongFunction

/**
 * feature-store.yaml redis_store.refresh_must_not_replace_newer, with the real repository: what FeatureHub sends
 * while the store refreshes from Redis is neither lost nor undone.
 */
class RefreshOverlapSpec extends Specification {
  /** runs what the repository gives it straight away or, while held, once released: its listeners are told late */
  static class HeldExecutor extends AbstractExecutorService {
    boolean held = false
    List<Runnable> waiting = []

    @Override void execute(Runnable r) { if (held) waiting << r else r.run() }

    void release() {
      held = false
      while (waiting) waiting.remove(0).run()
    }

    @Override void shutdown() {}
    @Override List<Runnable> shutdownNow() { [] }
    @Override boolean isShutdown() { false }
    @Override boolean isTerminated() { false }
    @Override boolean awaitTermination(long timeout, TimeUnit unit) { true }
  }

  /** FeatureHub can send something just as the store gives the repository the features it read */
  static class InterruptedRepository extends ClientFeatureRepository {
    Closure asStoreLoads = {}

    InterruptedRepository(HeldExecutor executor) { super(executor) }

    private void interrupt(String source) {
      if (source == "redis-store") {
        def once = asStoreLoads
        asStoreLoads = {}
        once()
      }
    }

    @Override
    void updateFeatures(List<FeatureState> features, String source) {
      interrupt(source)
      super.updateFeatures(features, source)
    }

    @Override
    boolean updateFeaturesFromStore(RawUpdateFeatureListener store, LongFunction<List<FeatureState>> features,
                                    String source) {
      interrupt(source)
      return super.updateFeaturesFromStore(store, features, source)
    }
  }

  def redis = new RedisSessionStoreSpec.FakeRedis()
  ScheduledExecutorService scheduler = Stub()
  def executor = new HeldExecutor()
  def repo = new InterruptedRepository(executor)
  def mapper = new Jackson2ObjectMapper()
  UUID envId = UUID.fromString("a1b2c3d4-0000-4000-8000-000000000001")
  String dataKey = "featurehub_${envId}"
  String shaKey = "featurehub_${envId}_sha"
  // the store's writes waiting to be made, while they are held
  List<Runnable> writes = []
  boolean holdWrites = false

  UUID lingId = UUID.fromString("00000000-0000-4000-8000-00000000000a")
  UUID ormId = UUID.fromString("00000000-0000-4000-8000-00000000000b")
  UUID pastryId = UUID.fromString("00000000-0000-4000-8000-00000000000c")

  private RedisSessionStore store() {
    FeatureHubConfig config = Stub() {
      getEnvironmentId() >> envId
      getInternalRepository() >> repo
      apiKeys() >> ['ling*orm']
      isReadOnly() >> false
      isServerEvaluation() >> false
    }
    return new RedisSessionStore(redis, config,
      RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build()) {
      @Override
      ScheduledExecutorService buildScheduler() { return scheduler }

      @Override
      Executor buildWriter() { return { Runnable r -> if (holdWrites) writes << r else r.run() } as Executor }
    }
  }

  private static FeatureState feature(UUID id, String key, long version) {
    new FeatureState().id(id).key(key).version(version).l(false).type(FeatureValueType.BOOLEAN).value(true)
  }

  private void inRedis(List<FeatureState> features) {
    redis.values[dataKey] = mapper.writeValueAsString(features)
    redis.values[shaKey] = FeatureSetSha.sha(features)
  }

  private Map<String, Long> storedVersions() {
    mapper.readFeatureStates(redis.values[dataKey]).collectEntries { [(it.key): it.version] }
  }

  private Map<String, Long> held() {
    repo.allFeatures.findAll { it.exists() }.collectEntries { [(it.key): it.feature.fs.version] }
  }

  /** the application holds ling and orm, and another process has written a newer ling */
  private RedisSessionStore startedThenOtherProcessWrote() {
    def s = store()
    repo.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    inRedis([feature(lingId, "ling", 2), feature(ormId, "orm", 1)])
    return s
  }

  private void fromFeatureHub(String what) {
    switch (what) {
      case "a new feature": repo.updateFeature(feature(pastryId, "kwong-pastry", 1), "featurehub-edge"); break
      case "a deletion": repo.deleteFeature(feature(ormId, "orm", 1), "featurehub-edge"); break
      case "a full set": repo.updateFeatures([feature(lingId, "ling", 1), feature(pastryId, "kwong-pastry", 1)],
        "featurehub-edge"); break
    }
  }

  def "redis-refresh-keeps-newer: #what arriving just as a refresh gives the repository what it read isn't undone"() {
    given:
      def s = startedThenOtherProcessWrote()
      repo.asStoreLoads = { fromFeatureHub(what) }
    when:
      s.refreshIfChanged()
      s.refreshIfChanged()
    then:
      held() == after
      storedVersions() == after
    where:
      what            | after
      "a new feature" | [ling: 2L, orm: 1L, "kwong-pastry": 1L]
      "a deletion"    | [ling: 2L]
      "a full set"    | [ling: 2L, "kwong-pastry": 1L]
  }

  def "redis-refresh-keeps-newer: #what the repository has but the store hasn't been told of isn't undone by a refresh"() {
    given:
      def s = startedThenOtherProcessWrote()
      redis.onGet = { String key ->
        if (key == dataKey) {
          redis.onGet = {}
          executor.held = true
          fromFeatureHub(what)
        }
      }
    when: "the store refreshes before the repository has told it"
      s.refreshIfChanged()
    then: "the repository has what FeatureHub sent"
      held().containsKey("kwong-pastry") == after.containsKey("kwong-pastry")
      held().containsKey("orm") == after.containsKey("orm")
    when: "it has been told"
      executor.release()
      s.refreshIfChanged()
    then:
      held() == after
      storedVersions() == after
    where:
      what            | after
      "a new feature" | [ling: 2L, orm: 1L, "kwong-pastry": 1L]
      "a deletion"    | [ling: 2L]
      "a full set"    | [ling: 2L, "kwong-pastry": 1L]
  }

  def "redis-single-update-first: an update the store hasn't been told of when it starts doesn't leave the repository waiting for the stored set"() {
    given:
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1)])
      redis.onGet = { String key ->
        if (key == dataKey) {
          redis.onGet = {}
          executor.held = true
          fromFeatureHub("a new feature")
        }
      }
    when:
      store()
    then:
      held().containsKey("kwong-pastry")
    when: "it is told, with no refresh"
      executor.release()
    then:
      held() == [ling: 1L, orm: 1L, "kwong-pastry": 1L]
      storedVersions() == held()
  }

  def "a feature that wasn't written, as Redis was empty and there had been no full set, is kept by a refresh"() {
    given:
      def s = store()
      fromFeatureHub("a new feature")
    when: "another process writes a set without it"
      inRedis([feature(lingId, "ling", 1)])
      s.refreshIfChanged()
    then:
      held() == [ling: 1L, "kwong-pastry": 1L]
  }

  def "redis-refresh-keeps-newer: an update that can't be made into JSON is kept as any other that can't be written"() {
    given:
      def s = startedThenOtherProcessWrote()
      def broken = Spy(mapper)
      broken./write.*/(*_) >> { throw new IOException("no JSON") }
      repo.setJsonConfigObjectMapper(broken)
    when:
      fromFeatureHub("a new feature")
      s.refreshIfChanged()
    then:
      held() == [ling: 2L, orm: 1L, "kwong-pastry": 1L]
  }

  def "redis-removal-given-up: a feature deleted while its own write is being given up doesn't come back"() {
    given: "no full set yet, and Redis refuses writes"
      def s = store()
      inRedis([feature(lingId, "ling", 1)])
      redis.otherProcess = { true }
      holdWrites = true
      fromFeatureHub("a new feature")
      repo.deleteFeature(feature(pastryId, "kwong-pastry", 1), "featurehub-edge")
    when: "both writes run, and then the store refreshes"
      holdWrites = false
      while (writes) writes.remove(0).run()
      redis.otherProcess = { false }
      s.refreshIfChanged()
    then:
      held() == [ling: 1L]
  }
}
