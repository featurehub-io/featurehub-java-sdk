package io.featurehub.sdk.redis

import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.FeatureSetSha
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.function.Function

/**
 * feature-store.yaml redis_store, against an in-memory Redis whose writes another "process" can interrupt.
 */
class RedisSessionStoreSpec extends Specification {
  static class FakeRedis implements RedisStoreAdapter {
    Map<String, String> values = [:]
    int writes = 0
    // run before a watched update writes, as another process would: returning true interrupts it
    Closure<Boolean> otherProcess = { false }

    @Override String get(String key) { values[key] }
    @Override void set(String key, String value) { values[key] = value }

    @Override
    boolean watchedUpdate(String dataKey, String shaKey, Function<String[], String[]> computeNew) {
      def result = computeNew.apply([values[dataKey], values[shaKey]] as String[])
      if (result == null) return true
      if (otherProcess()) return false
      values[dataKey] = result[0]
      values[shaKey] = result[1]
      writes++
      return true
    }
  }

  FakeRedis redis = new FakeRedis()
  FeatureHubConfig config = Mock()
  InternalFeatureRepository repo = Mock()
  def mapper = new Jackson2ObjectMapper()
  ScheduledExecutorService scheduler = Mock()
  List<String> apiKeys = ['ling*orm']
  UUID envId = UUID.fromString("a1b2c3d4-0000-4000-8000-000000000001")
  String dataKey = "featurehub_${envId}"
  String shaKey = "featurehub_${envId}_sha"

  UUID lingId = UUID.fromString("00000000-0000-4000-8000-00000000000a")
  UUID ormId = UUID.fromString("00000000-0000-4000-8000-00000000000b")
  UUID pastryId = UUID.fromString("00000000-0000-4000-8000-00000000000c")

  def setup() {
    config.getEnvironmentId() >> envId
    config.getInternalRepository() >> repo
    config.apiKeys() >> { apiKeys }
    repo.getJsonObjectMapper() >> mapper
  }

  private RedisSessionStore store(RedisSessionStoreOptions opts = RedisSessionStoreOptions.builder().backoffTimeoutMs(0).build()) {
    return new RedisSessionStore(redis, config, opts) {
      @Override
      ScheduledExecutorService buildScheduler() { return scheduler }
    }
  }

  private static FeatureState feature(UUID id, String key, long version, Object value = true) {
    new FeatureState().id(id).key(key).version(version).l(false)
      .type(value instanceof Boolean ? FeatureValueType.BOOLEAN : FeatureValueType.STRING).value(value)
  }

  private void inRedis(List<FeatureState> features) {
    redis.values[dataKey] = mapper.writeValueAsString(features)
    redis.values[shaKey] = FeatureSetSha.sha(features)
  }

  private List<FeatureState> stored() {
    mapper.readFeatureStates(redis.values[dataKey])
  }

  private Map<String, Long> storedVersions() {
    stored().collectEntries { [(it.key): it.version] }
  }

  def "attach: features in Redis are loaded into the repository from the redis-store source"() {
    given:
      inRedis([feature(lingId, "ling", 2)])
    when:
      def s = store()
    then:
      1 * repo.updateFeatures({ it*.key == ["ling"] }, "redis-store")
      1 * repo.registerRawUpdateFeatureListener(_)
      1 * scheduler.scheduleAtFixedRate(_, 300, 300, TimeUnit.SECONDS)
      s.connected
  }

  def "attach: without a sha key nothing is loaded, and unreadable features are ignored"() {
    given:
      redis.values[dataKey] = data
      if (sha) redis.values[shaKey] = sha
    when:
      store()
    then:
      0 * repo.updateFeatures(*_)
      1 * repo.registerRawUpdateFeatureListener(_)
    where:
      data                  | sha
      '[{"id":"x"}]'        | null
      'kwong pastry'        | 'abc'
  }

  def "redis-refuses: a server-evaluated key is never attached, its features belong to one context"() {
    given:
      config.isServerEvaluation() >> true
      inRedis([feature(lingId, "ling", 2)])
    when:
      def s = store()
    then:
      !s.connected
      0 * repo.updateFeatures(*_)
      0 * repo.registerRawUpdateFeatureListener(_)
      0 * scheduler._
    when:
      s.close()
    then:
      noExceptionThrown()
  }

  def "redis-refuses: without an API key it is never attached, as nothing names whose features they are"() {
    given:
      apiKeys = []
      inRedis([feature(lingId, "ling", 2)])
    when:
      def s = store()
    then:
      !s.connected
      0 * repo.updateFeatures(*_)
      0 * repo.registerRawUpdateFeatureListener(_)
      0 * scheduler._
  }

  def "own-source-ignored: updates from the store's own source are not written back"() {
    given:
      def s = store()
    when:
      s.updateFeatures([feature(lingId, "ling", 1)], "redis-store")
      s.updateFeature(feature(lingId, "ling", 1), "redis-store")
      s.deleteFeature(feature(lingId, "ling", 1), "redis-store")
    then:
      redis.writes == 0
  }

  def "a full set is written with its SHA when Redis holds nothing"() {
    given:
      def s = store()
      def features = [feature(lingId, "ling", 1), feature(ormId, "orm", 4, "always wonder")]
    when:
      s.updateFeatures(features, "featurehub-edge")
    then:
      storedVersions() == [ling: 1L, orm: 4L]
      redis.values[shaKey] == FeatureSetSha.sha(features)
      stored().find { it.key == "orm" }.value == "always wonder"
  }

  def "an empty string is a value: it is written to Redis, and read back from it"() {
    given:
      def s = store()
    when: "FeatureHub sends a string feature set to the empty string"
      s.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 4, "")], "featurehub-edge")
    then:
      redis.values[dataKey].contains('"value":""')
      stored().find { it.key == "orm" }.value == ""
    when: "another process wrote one"
      redis.values[dataKey] = '[{"id":"' + pastryId + '","key":"kwong-pastry","version":7,"type":"STRING","l":false,"value":""}]'
      redis.values[shaKey] = "fwend"
      store()
    then:
      1 * repo.updateFeatures({ it*.key == ["kwong-pastry"] && it[0].value == "" }, "redis-store")
  }

  def "redis-merge: a write after another process wrote keeps the higher version of each feature"() {
    given:
      def s = store()
      inRedis([feature(lingId, "ling", 5), feature(ormId, "orm", 1), feature(pastryId, "kwong-pastry", 2)])
    when: "this process has an older ling, a newer orm, and no idea about kwong-pastry"
      s.updateFeature(feature(lingId, "ling", 3), "featurehub-edge")
      s.updateFeature(feature(ormId, "orm", 2), "featurehub-edge")
    then:
      storedVersions() == [ling: 5L, orm: 2L, "kwong-pastry": 2L]
  }

  def "nothing is written when nothing changes, ours being the same or all older"() {
    given:
      def s = store()
      inRedis([feature(lingId, "ling", 5)])
    when:
      s.updateFeature(feature(lingId, "ling", 5), "featurehub-edge")
      s.updateFeature(feature(lingId, "ling", 4), "featurehub-edge")
    then:
      redis.writes == 0
  }

  def "redis-removals: a full set removes a feature this process last saw that it leaves out, though no version changed"() {
    given: "this process loaded ling and orm"
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1)])
      def s = store()
    when: "FeatureHub's full set no longer has orm"
      s.updateFeatures([feature(lingId, "ling", 1)], "featurehub-edge")
    then:
      storedVersions() == [ling: 1L]
  }

  def "redis-removals: a full set keeps a feature another process added since this one last read"() {
    given:
      inRedis([feature(lingId, "ling", 1)])
      def s = store()
    and: "another process adds kwong-pastry"
      inRedis([feature(lingId, "ling", 1), feature(pastryId, "kwong-pastry", 1)])
    when:
      s.updateFeatures([feature(lingId, "ling", 2)], "featurehub-edge")
    then:
      storedVersions() == [ling: 2L, "kwong-pastry": 1L]
  }

  def "redis-removals: a deletion removes the feature by id even if another process wrote first"() {
    given:
      inRedis([feature(lingId, "ling", 1)])
      def s = store()
      inRedis([feature(lingId, "ling", 3), feature(ormId, "orm", 1)])
    when:
      s.deleteFeature(feature(lingId, "ling", 4), "featurehub-edge")
    then:
      storedVersions() == [orm: 1L]
  }

  def "redis-removals: a deletion leaves a feature made again with the same key, as it has a new id"() {
    given:
      def s = store()
      def again = UUID.fromString("00000000-0000-4000-8000-0000000000ff")
      inRedis([feature(again, "ling", 1)])
    when:
      s.deleteFeature(feature(lingId, "ling", 1), "featurehub-edge")
    then:
      storedVersions() == [ling: 1L]
      redis.writes == 0
  }

  def "a deletion without an id removes the stored feature by key"() {
    given:
      def s = store()
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1)])
    when:
      s.deleteFeature(new FeatureState().key("ling"), "featurehub-edge")
    then:
      storedVersions() == [orm: 1L]
  }

  def "a deletion of a feature Redis doesn't have writes nothing"() {
    given:
      def s = store()
      inRedis([feature(ormId, "orm", 1)])
    when:
      s.deleteFeature(feature(lingId, "ling", 1), "featurehub-edge")
    then:
      redis.writes == 0
  }

  def "a write another process interrupts is tried again, merging what that process wrote"() {
    given:
      def s = store()
      def interruptions = 2
      redis.otherProcess = {
        if (interruptions-- > 0) {
          inRedis([feature(ormId, "orm", 7)])
          return true
        }
        false
      }
    when:
      s.updateFeature(feature(lingId, "ling", 1), "featurehub-edge")
    then:
      storedVersions() == [orm: 7L, ling: 1L]
  }

  def "after retryUpdateCount interrupted writes it gives up"() {
    given:
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(3).build())
      def attempts = 0
      redis.otherProcess = { attempts++; true }
    when:
      s.updateFeature(feature(lingId, "ling", 1), "featurehub-edge")
    then:
      attempts == 3
      redis.writes == 0
  }

  def "refresh: when another process has written, its features are loaded"() {
    given:
      inRedis([feature(lingId, "ling", 1)])
      def s = store()
      inRedis([feature(lingId, "ling", 2), feature(ormId, "orm", 1)])
    when:
      s.refreshIfChanged()
    then:
      1 * repo.updateFeatures({ it*.key == ["ling", "orm"] }, "redis-store")
  }

  def "refresh: nothing is loaded when the sha is unchanged, including after our own write, or not set"() {
    given:
      def s = store()
      s.updateFeature(feature(lingId, "ling", 1), "featurehub-edge")
    when:
      s.refreshIfChanged()
    then:
      0 * repo.updateFeatures(*_)
    when:
      redis.values.clear()
      s.refreshIfChanged()
    then:
      0 * repo.updateFeatures(*_)
  }

  def "a Redis that fails is logged, never thrown at the repository"() {
    given:
      def broken = Mock(RedisStoreAdapter)
      broken.get(_) >> { throw new RuntimeException("connection refused") }
      broken.watchedUpdate(*_) >> { throw new RuntimeException("connection refused") }
      def s = new RedisSessionStore(broken, config, RedisSessionStoreOptions.defaults()) {
        @Override
        ScheduledExecutorService buildScheduler() { return scheduler }
      }
    when:
      s.updateFeature(feature(lingId, "ling", 1), "featurehub-edge")
      s.refreshIfChanged()
    then:
      noExceptionThrown()
  }

  def "close shuts down the refresh"() {
    given:
      def s = store()
    when:
      s.close()
    then:
      1 * scheduler.shutdownNow()
  }
}
