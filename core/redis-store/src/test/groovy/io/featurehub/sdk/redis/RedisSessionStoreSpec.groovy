package io.featurehub.sdk.redis

import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.FeatureSetSha
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureRolloutStrategy
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.Executor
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
    // run as a key is read, before its value is returned: FeatureHub answering meanwhile, or Redis failing
    Closure onGet = { String key -> }

    // every command sent, by name: a read-only store only reads
    List<String> commands = []
    // run as both keys are read together, before their values are returned
    Closure onReadTogether = { }

    @Override String get(String key) { commands << 'GET'; onGet(key); values[key] }
    @Override void set(String key, String value) { commands << 'SET'; values[key] = value }

    @Override
    String[] readTogether(String dataKey, String shaKey) {
      commands << 'MGET'
      onReadTogether()
      [values[dataKey], values[shaKey]] as String[]
    }

    @Override
    boolean watchedUpdate(String dataKey, String shaKey, Function<String[], String[]> computeNew) {
      commands << 'WATCH'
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
    // as the interface does by default, so the tests see what is loaded
    repo.updateFeaturesFromStore(*_) >> { store, features, source ->
      def set = features.apply(-1)
      if (set != null) repo.updateFeatures(set, source)
      return set != null
    }
  }

  private RedisSessionStore store(RedisSessionStoreOptions opts = RedisSessionStoreOptions.builder().backoffTimeoutMs(0).build()) {
    return new RedisSessionStore(redis, config, opts) {
      @Override
      ScheduledExecutorService buildScheduler() { return scheduler }

      // written as the update arrives, so each test sees the result straight away
      @Override
      Executor buildWriter() { return { Runnable r -> r.run() } as Executor }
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

  // what a store could undo, compared as JSON reads it back
  private static List<Object> fields(FeatureState f) {
    [f.key, f.l, f.type, f.value?.toString(), f.strategies?.collect { it.id }]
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

  def "a deletion with an id removes a stored feature that has no id, by key"() {
    given:
      def s = store()
      inRedis([new FeatureState().key("ling").version(1).type(FeatureValueType.BOOLEAN).value(true).l(false), feature(ormId, "orm", 1)])
    when:
      s.deleteFeature(feature(lingId, "ling", 2), "featurehub-edge")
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
      inRedis([feature(ormId, "orm", 6)])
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
      inRedis([feature(ormId, "orm", 6)])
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
      def s = new RedisSessionStore(broken, config, RedisSessionStoreOptions.builder().backoffTimeoutMs(0).build()) {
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

  // --- feature-store.yaml 1.3.0 ---

  /** the store as the repository sees it: registered as a raw listener */
  private RedisSessionStore registered

  private void captureListener() {
    repo.registerRawUpdateFeatureListener(_) >> { args -> registered = args[0]; repo }
  }

  /** runs on its own thread, as the repository tells its listeners, and waits until it is blocked on the store */
  private Thread fromFeatureHub(Closure update) {
    def t = Thread.start(update)
    def until = System.currentTimeMillis() + 5000
    while (t.alive && t.state != Thread.State.BLOCKED && System.currentTimeMillis() < until) {
      Thread.sleep(5)
    }
    return t
  }

  def "redis-follows-first: a full set FeatureHub sends while the store reads Redis is written, and the stored features don't replace it"() {
    given: "Redis has an older set"
      inRedis([feature(lingId, "ling", 1), feature(pastryId, "kwong-pastry", 1)])
      captureListener()
      Thread featureHub = null
      redis.onGet = { String key ->
        if (key == shaKey && featureHub == null) {
          featureHub = fromFeatureHub {
            registered?.updateFeatures([feature(lingId, "ling", 2), feature(ormId, "orm", 1)], "featurehub-edge")
          }
        }
      }
    when:
      store()
      featureHub.join(5000)
    then: "the stored features were not given to the repository"
      0 * repo.updateFeatures(_, "redis-store")
    and: "FeatureHub's set was written, without what it leaves out"
      storedVersions() == [ling: 2L, orm: 1L]
  }

  def "redis-no-lone-feature: with Redis empty a single update is written only as part of a full set"() {
    given:
      def s = store()
    when: "no full set has been seen"
      s.updateFeature(feature(lingId, "ling", 1), "featurehub-edge")
    then:
      redis.writes == 0
      redis.values.isEmpty()
    when: "a full set is seen, then Redis loses everything"
      s.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
      redis.values.clear()
      s.updateFeature(feature(lingId, "ling", 2), "featurehub-edge")
    then: "the whole set is written with the update"
      storedVersions() == [ling: 2L, orm: 1L]
  }

  def "redis-undelivered: a newer feature another process wrote, merged into this process's write, reaches the repository at the next refresh, once"() {
    given:
      def s = store()
      s.updateFeatures([feature(lingId, "ling", 1)], "featurehub-edge")
    and: "another process adds kwong-pastry"
      inRedis([feature(lingId, "ling", 1), feature(pastryId, "kwong-pastry", 1)])
    when: "this process writes an update, merging in kwong-pastry"
      s.updateFeature(feature(lingId, "ling", 2), "featurehub-edge")
      s.refreshIfChanged()
      s.refreshIfChanged()
    then:
      storedVersions() == [ling: 2L, "kwong-pastry": 1L]
      1 * repo.updateFeatures({ it*.key.toSet() == ["ling", "kwong-pastry"].toSet() }, "redis-store")
  }

  def "redis-refresh-keeps-newer and redis-refresh-records-stored: a refresh with FeatureHub's full set waiting doesn't load, and the set still removes what it leaves out"() {
    given:
      inRedis([feature(lingId, "ling", 1)])
      captureListener()
      def s = store()
    and: "another process adds kwong-pastry, and FeatureHub sends a set without it while the refresh reads Redis"
      inRedis([feature(lingId, "ling", 1), feature(pastryId, "kwong-pastry", 1)])
      Thread featureHub = null
      redis.onGet = { String key ->
        if (key == dataKey && featureHub == null) {
          featureHub = fromFeatureHub { registered.updateFeatures([feature(lingId, "ling", 2)], "featurehub-edge") }
        }
      }
    when:
      s.refreshIfChanged()
      featureHub.join(5000)
    then: "the refresh did not take FeatureHub's ling:2 from the repository"
      0 * repo.updateFeatures(_, "redis-store")
    and: "the set, written, removed kwong-pastry"
      storedVersions() == [ling: 2L]
  }

  def "redis-refresh-keeps-newer: a write that fails is tried again, and one given up is kept in what a refresh loads"() {
    given:
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(3).build())
      s.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    when: "Redis fails once"
      def failures = 1
      redis.otherProcess = { if (failures-- > 0) throw new RuntimeException("connection reset"); false }
      s.updateFeature(feature(lingId, "ling", 2), "featurehub-edge")
    then: "it is tried again"
      storedVersions() == [ling: 2L, orm: 1L]
    when: "an update can't be written at all, then another process adds kwong-pastry"
      redis.otherProcess = { true }
      s.updateFeature(feature(ormId, "orm", 2), "featurehub-edge")
      redis.otherProcess = { false }
      inRedis([feature(lingId, "ling", 2), feature(ormId, "orm", 1), feature(pastryId, "kwong-pastry", 1)])
      s.refreshIfChanged()
    then: "the refresh keeps orm:2, which could not be written"
      1 * repo.updateFeatures({ it.collectEntries { f -> [(f.key): f.version] } == [ling: 2L, orm: 2L, "kwong-pastry": 1L] }, "redis-store")
  }

  def "redis-refresh-keeps-renames: a refresh keeps ling as FeatureHub sent it when the stored copy has the same version (#what)"() {
    given: "Redis has ling at version 1, and FeatureHub sends it at version 1 with a different #what"
      def redisCopy = feature(lingId, "ling", 1, "kwong pastry")
      def sent = change(feature(lingId, "ling", 1, "kwong pastry"))
      inRedis([redisCopy])
      def s = store()
      s.updateFeatures([sent], "featurehub-edge")
      List<FeatureState> loaded = null
    when: "another process adds orm, and a refresh runs"
      inRedis([redisCopy, feature(ormId, "orm", 1)])
      s.refreshIfChanged()
    then: "the repository is given orm, and ling as it was sent"
      1 * repo.updateFeatures(_, "redis-store") >> { args -> loaded = args[0] }
      loaded.find { it.id == ormId }.version == 1L
      fields(loaded.find { it.id == lingId }) == fields(sent)
    when: "Redis is emptied, and orm changes"
      redis.values.clear()
      s.updateFeature(feature(ormId, "orm", 2), "featurehub-edge")
    then: "ling is written as it was sent"
      fields(stored().find { it.id == lingId }) == fields(sent)
    where:
      what         | change
      "lock"       | { FeatureState f -> f.l(true) }
      "value"      | { FeatureState f -> f.value("chago") }
      "type"       | { FeatureState f -> f.type(FeatureValueType.NUMBER).value(3) }
      "key"        | { FeatureState f -> f.key("lingling") }
      "strategy"   | { FeatureState f -> f.strategies([new FeatureRolloutStrategy().id("isaan").value("char-siu")]) }
  }

  def "redis-older-set-keeps-newer: a full set with an older ling keeps the newer one this process has (#redisHas)"() {
    given: "ling at version 5 could not be written"
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
      s.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
      redis.otherProcess = { true }
      s.updateFeature(feature(lingId, "ling", 5), "featurehub-edge")
      redis.otherProcess = { false }
      if (redisHas == "nothing") redis.values.clear()
    when: "a full set has it at version 1"
      s.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    then: "Redis has version 5"
      storedVersions() == [ling: 5L, orm: 1L]
    when: "Redis is emptied, and orm changes"
      redis.values.clear()
      s.updateFeature(feature(ormId, "orm", 2), "featurehub-edge")
    then: "version 5 is still what this process holds"
      storedVersions() == [ling: 5L, orm: 2L]
    where:
      redisHas << ["the set", "nothing"]
  }

  def "redis-older-set-keeps-newer: a full set with ling at an older version under another key has been renamed, and is used"() {
    given:
      def s = store()
      s.updateFeatures([feature(lingId, "ling", 1)], "featurehub-edge")
      s.updateFeature(feature(lingId, "ling", 5), "featurehub-edge")
      redis.values.clear()
    when:
      s.updateFeatures([feature(lingId, "lingling", 1)], "featurehub-edge")
    then:
      stored()*.key == ["lingling"]
  }

  def "redis-featurehub-only: features another store supplied are not written to Redis"() {
    given:
      def s = store()
      inRedis([feature(ormId, "orm", 1)])
    when:
      s.updateFeatures([feature(lingId, "ling", 0)], "local-yaml-store")
      s.updateFeature(feature(lingId, "ling", 0), "local-yaml-store")
      s.deleteFeature(feature(ormId, "orm", 1), "local-session-store")
    then:
      redis.writes == 0
  }

  def "a sha whose features have gone doesn't count as nothing to write"() {
    given: "Redis has lost the features but kept their sha"
      redis.values[shaKey] = FeatureSetSha.sha([feature(lingId, "ling", 1)])
      def s = store()
    when:
      s.updateFeatures([feature(lingId, "ling", 1)], "featurehub-edge")
    then:
      storedVersions() == [ling: 1L]
  }

  def "refresh: a change whose features couldn't be read is read again at the next refresh"() {
    given:
      inRedis([feature(lingId, "ling", 1)])
      def s = store()
      inRedis([feature(lingId, "ling", 2)])
      def failures = 1
      redis.onGet = { String key -> if (key == dataKey && failures-- > 0) throw new RuntimeException("timed out") }
    when:
      s.refreshIfChanged()
      s.refreshIfChanged()
    then:
      1 * repo.updateFeatures({ it[0].version == 2L }, "redis-store")
  }

  private Map<String, Long> versions(List<FeatureState> features) {
    features.collectEntries { [(it.key): it.version] }
  }

  def "redis-single-update-first: a single update that arrives while the store reads Redis doesn't leave the repository waiting for the stored set"() {
    given:
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1)])
      captureListener()
      Thread featureHub = null
      redis.onGet = { String key ->
        if (key == shaKey && featureHub == null) {
          featureHub = fromFeatureHub { registered.updateFeature(feature(pastryId, "kwong-pastry", 1), "featurehub-edge") }
        }
      }
    when:
      store()
      featureHub.join(5000)
    then: "once the update is written the repository is given the stored set with it, without waiting for refreshInterval"
      1 * repo.updateFeatures({ versions(it) == [ling: 1L, orm: 1L, "kwong-pastry": 1L] }, "redis-store")
      storedVersions() == [ling: 1L, orm: 1L, "kwong-pastry": 1L]
  }

  def "redis-removal-given-up: a deletion whose write was given up isn't brought back by a refresh, and the next write removes it"() {
    given:
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
      s.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    and: "FeatureHub deletes orm, but Redis can't be written"
      redis.otherProcess = { true }
      s.deleteFeature(feature(ormId, "orm", 1), "featurehub-edge")
      redis.otherProcess = { false }
    when: "another process writes a set that still has orm"
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1), feature(pastryId, "kwong-pastry", 1)])
      def writes = redis.writes
      s.refreshIfChanged()
    then: "the refresh doesn't bring orm back, and writes nothing"
      1 * repo.updateFeatures({ versions(it) == [ling: 1L, "kwong-pastry": 1L] }, "redis-store")
      redis.writes == writes
    when: "the next update is written"
      s.updateFeature(feature(lingId, "ling", 2), "featurehub-edge")
    then: "orm is removed"
      storedVersions() == [ling: 2L, "kwong-pastry": 1L]
  }

  def "redis-removal-given-up: a full set's removal that was given up is kept unless another process stored a newer copy"() {
    given:
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1), feature(pastryId, "kwong-pastry", 1)])
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
    and: "FeatureHub's set leaves out orm and kwong-pastry, but Redis can't be written"
      redis.otherProcess = { true }
      s.updateFeatures([feature(lingId, "ling", 1)], "featurehub-edge")
      redis.otherProcess = { false }
    when: "another process stores a newer orm"
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 2), feature(pastryId, "kwong-pastry", 1)])
      s.refreshIfChanged()
    then: "the newer orm has been made again and is kept; kwong-pastry is not"
      1 * repo.updateFeatures({ versions(it) == [ling: 1L, orm: 2L] }, "redis-store")
  }

  def "redis-removal-given-up: a feature FeatureHub sends again is no longer removed"() {
    given:
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
      s.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
      redis.otherProcess = { true }
      s.deleteFeature(feature(ormId, "orm", 1), "featurehub-edge")
    when: "FeatureHub sends orm again, and Redis can't be written either time"
      s.updateFeature(feature(ormId, "orm", 1), "featurehub-edge")
      redis.otherProcess = { false }
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1), feature(pastryId, "kwong-pastry", 1)])
      s.refreshIfChanged()
    then:
      1 * repo.updateFeatures({ versions(it) == [ling: 1L, orm: 1L, "kwong-pastry": 1L] }, "redis-store")
  }

  def "redis-removal-given-up: a feature a given-up full set left out stays out at the version FeatureHub last sent"() {
    given: "this process loaded ling and orm"
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1)])
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
    and: "FeatureHub sends orm v3, then a full set without orm, and neither can be written"
      redis.otherProcess = { true }
      s.updateFeature(feature(ormId, "orm", 3), "featurehub-edge")
      s.updateFeatures([feature(lingId, "ling", 1)], "featurehub-edge")
      redis.otherProcess = { false }
    when: "another process writes orm v3"
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 3)])
      s.refreshIfChanged()
    then: "the refresh doesn't bring orm back"
      1 * repo.updateFeatures({ versions(it) == [ling: 1L] }, "redis-store")
  }

  def "redis-removal-given-up: a #what given up after reading a newer stored copy remembers that version"() {
    given: "this process knows orm v1, and another process has stored orm v2"
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1)])
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 2)])
    and: "FeatureHub removes orm, and every attempt loses the race"
      redis.otherProcess = { true }
      if (what == "deletion") {
        s.deleteFeature(feature(ormId, "orm", 1), "featurehub-edge")
      } else {
        s.updateFeatures([feature(lingId, "ling", 1)], "featurehub-edge")
      }
      redis.otherProcess = { false }
    when: "another process writes a set that still has orm v2"
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 2), feature(pastryId, "kwong-pastry", 1)])
      s.refreshIfChanged()
    then: "the refresh doesn't bring orm back"
      1 * repo.updateFeatures({ versions(it) == [ling: 1L, "kwong-pastry": 1L] }, "redis-store")
    where:
      what << ["deletion", "full set"]
  }

  // --- feature-store.yaml 1.4.0 read_only ---

  private RedisSessionStore readOnlyStore(RedisSessionStoreOptions opts = RedisSessionStoreOptions.defaults()) {
    config.isReadOnly() >> true
    return store(opts)
  }

  def "read-only-loads: the stored features are loaded, and it says it has attached"() {
    given:
      inRedis([feature(lingId, "ling", 2), feature(ormId, "orm", 1)])
    when:
      def s = readOnlyStore()
    then:
      1 * repo.updateFeatures({ versions(it) == [ling: 2L, orm: 1L] }, true, "redis-store")
      1 * config.sharedStoreAttached(_)
      s.connected
  }

  def "read-only-refreshes: every 5 seconds unless an interval is given, which may be the 300 seconds a store otherwise has"() {
    when:
      readOnlyStore(opts)
    then:
      1 * scheduler.scheduleAtFixedRate(_, seconds, seconds, TimeUnit.SECONDS)
    where:
      opts                                                               | seconds
      RedisSessionStoreOptions.defaults()                                | 5
      RedisSessionStoreOptions.builder().refreshTimeoutSeconds(1).build()   | 1
      RedisSessionStoreOptions.builder().refreshTimeoutSeconds(300).build() | 300
  }

  def "a store that is not read-only still refreshes every 300 seconds by default"() {
    when:
      store(RedisSessionStoreOptions.defaults())
    then:
      1 * scheduler.scheduleAtFixedRate(_, 300, 300, TimeUnit.SECONDS)
  }

  def "read-only-refuses: a refresh interval of 0 or less is a validation error"() {
    when:
      readOnlyStore(RedisSessionStoreOptions.builder().refreshTimeoutSeconds(seconds).build())
    then:
      thrown(io.featurehub.client.FeatureHubValidationException)
      0 * scheduler._
    where:
      seconds << [0, -5]
  }

  def "read-only-refreshes: features another process adds, changes and removes arrive, and an unchanged store notifies nothing"() {
    given:
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1)])
      def s = readOnlyStore()
    when: "added and changed"
      inRedis([feature(lingId, "ling", 2), feature(ormId, "orm", 1), feature(pastryId, "kwong-pastry", 1, "mango")])
      s.refreshIfChanged()
    then:
      1 * repo.updateFeatures({ versions(it) == [ling: 2L, orm: 1L, "kwong-pastry": 1L] }, true, "redis-store")
    when: "unchanged"
      s.refreshIfChanged()
    then:
      0 * repo.updateFeatures(*_)
    when: "removed"
      inRedis([feature(lingId, "ling", 2)])
      s.refreshIfChanged()
    then:
      1 * repo.updateFeatures({ versions(it) == [ling: 2L] }, true, "redis-store")
  }

  def "read-only: the features and their sha are read together, so a write meanwhile is not read twice"() {
    given:
      inRedis([feature(lingId, "ling", 1)])
      def s = readOnlyStore()
      inRedis([feature(lingId, "ling", 2)])
      redis.onReadTogether = { inRedis([feature(lingId, "ling", 3)]); redis.onReadTogether = {} }
    when:
      s.refreshIfChanged()
    then:
      1 * repo.updateFeatures({ versions(it) == [ling: 3L] }, true, "redis-store")
    when:
      s.refreshIfChanged()
    then:
      0 * repo.updateFeatures(*_)
  }

  def "read-only-never-writes: updates the application gives the repository are never written, an empty store included"() {
    given:
      if (stored) inRedis([feature(lingId, "ling", 1)])
      def s = readOnlyStore()
    when:
      s.updateFeatures([feature(lingId, "ling", 4), feature(ormId, "orm", 1)], "featurehub-edge")
      s.updateFeature(feature(pastryId, "kwong-pastry", 1, "mango"), "featurehub-edge")
      s.deleteFeature(feature(lingId, "ling", 4), "featurehub-edge")
      s.refreshIfChanged()
    then:
      redis.commands.every { it in ['GET', 'MGET'] }
      redis.writes == 0
      stored ? storedVersions() == [ling: 1L] : redis.values.isEmpty()
    where:
      stored << [true, false]
  }

  def "read-only-late: an empty store, or one out of reach, loads nothing, and the features arrive once they can be read"() {
    given:
      def down = true
      redis.onGet = { key -> if (unreachable && down) throw new RuntimeException("connection refused") }
    when:
      def s = readOnlyStore()
    then:
      noExceptionThrown()
      s.connected
      0 * repo.updateFeatures(*_)
    when:
      s.refreshIfChanged()
    then:
      0 * repo.updateFeatures(*_)
    when:
      down = false
      inRedis([])
      s.refreshIfChanged()
    then: "a stored [] counts"
      1 * repo.updateFeatures([], true, "redis-store")
    when:
      inRedis([feature(lingId, "ling", 1)])
      s.refreshIfChanged()
    then:
      1 * repo.updateFeatures({ versions(it) == [ling: 1L] }, true, "redis-store")
    where:
      unreachable << [false, true]
  }

  def "read-only-keeps: a store that fails, is emptied or holds something unreadable changes nothing, and later changes still arrive"() {
    given:
      inRedis([feature(lingId, "ling", 1)])
      def s = readOnlyStore()
      def failing = false
      redis.onGet = { key -> if (failing) throw new RuntimeException("connection reset") }
    when: "failing"
      failing = true
      s.refreshIfChanged()
    then:
      noExceptionThrown()
      0 * repo._
    when: "emptied"
      failing = false
      redis.values.clear()
      s.refreshIfChanged()
    then:
      0 * repo._
    when: "a sha without its features"
      redis.values[shaKey] = 'tofu'
      s.refreshIfChanged()
    then:
      0 * repo.updateFeatures(*_)
    when: "unreadable"
      redis.values[dataKey] = 'kwong pastry'
      s.refreshIfChanged()
    then:
      0 * repo.updateFeatures(*_)
    when: "a JSON null, which is not an empty set"
      redis.values[dataKey] = 'null'
      s.refreshIfChanged()
    then:
      0 * repo.updateFeatures(*_)
    when: "the same sha, now with its features: read again, not passed over"
      redis.values[dataKey] = mapper.writeValueAsString([feature(lingId, "ling", 2)])
      s.refreshIfChanged()
    then:
      1 * repo.updateFeatures({ versions(it) == [ling: 2L] }, true, "redis-store")
    when: "a later change"
      inRedis([feature(lingId, "ling", 3)])
      s.refreshIfChanged()
    then:
      1 * repo.updateFeatures({ versions(it) == [ling: 3L] }, true, "redis-store")
  }

  def "read-only-last: another store's full set is followed by the features last read, again, from memory, even with Redis out of reach"() {
    given:
      captureListener()
      inRedis([feature(lingId, "ling", 2), feature(ormId, "orm", 1)])
      def s = readOnlyStore()
      def down = false
      redis.onGet = { key -> if (down) throw new RuntimeException("connection refused") }
      def commands = redis.commands.size()
    when:
      down = unreachable
      registered.updateFeatures([feature(pastryId, "kwong-pastry", 0, "mango")], source)
    then:
      1 * repo.updateFeatures({ versions(it) == [ling: 2L, orm: 1L] }, true, "redis-store")
      redis.commands.size() == commands
      redis.writes == 0
    where:
      source              | unreachable
      "local-yaml-store"  | false
      "local-yaml-store"  | true
      "snapshot-store"    | false
  }

  def "read-only-last: its own notifications, the application's and FeatureHub's, single updates and deletions bring nothing again"() {
    given:
      captureListener()
      inRedis([feature(lingId, "ling", 2)])
      readOnlyStore()
    when:
      registered.updateFeatures([feature(lingId, "ling", 2)], "redis-store")
      registered.updateFeatures([feature(ormId, "orm", 1)], "featurehub-edge")
      registered.updateFeature(feature(ormId, "orm", 1), "local-yaml-store")
      registered.deleteFeature(feature(lingId, "ling", 2), "local-yaml-store")
    then:
      0 * repo.updateFeatures(*_)
      redis.writes == 0
  }

  def "read-only-last: before it has read anything, another store's full set brings nothing"() {
    given:
      captureListener()
      def s = readOnlyStore()
    when:
      registered.updateFeatures([feature(pastryId, "kwong-pastry", 0, "mango")], "local-yaml-store")
    then:
      0 * repo.updateFeatures(*_)
  }

  def "a write Redis keeps refusing is retried on the store's own thread, so the repository's thread is not held meanwhile"() {
    given:
      inRedis([feature(lingId, "ling", 1)])
      def attempts = 0
      redis.otherProcess = { attempts++; throw new RuntimeException("connection refused") }
      def s = new RedisSessionStore(redis, config,
        RedisSessionStoreOptions.builder().backoffTimeoutMs(100).retryUpdateCount(5).build()) {
        @Override
        ScheduledExecutorService buildScheduler() { return scheduler }
      }
    when:
      def start = System.currentTimeMillis()
      s.updateFeature(feature(lingId, "ling", 2), "featurehub-edge")
      def took = System.currentTimeMillis() - start
    then: "it returns at once, and the retries still happen"
      took < 100
      def until = System.currentTimeMillis() + 5000
      while (attempts < 5 && System.currentTimeMillis() < until) Thread.sleep(20)
      attempts == 5
    cleanup:
      s?.close()
  }

  def "redis-refuses: several API keys are never attached, as one environment's key would be given several environments' features"() {
    given:
      apiKeys = ['default/a1b2c3d4-0000-4000-8000-000000000001/ling*orm', 'default/b1b2c3d4-0000-4000-8000-000000000002/orm*korn']
      inRedis([feature(lingId, "ling", 2)])
    when:
      def s = store()
    then:
      !s.connected
      0 * repo.updateFeatures(*_)
      0 * repo.registerRawUpdateFeatureListener(_)
      0 * scheduler._
  }

  def "a refresh interval of 0 or less is a validation error whatever the mode"() {
    when:
      store(RedisSessionStoreOptions.builder().refreshTimeoutSeconds(seconds).build())
    then:
      thrown(io.featurehub.client.FeatureHubValidationException)
      0 * repo.registerRawUpdateFeatureListener(_)
      0 * scheduler._
    where:
      seconds << [0, -5]
  }

  def "redis_store.attach.on_error: what FeatureHub sent while Redis was out of reach at the start is written once Redis can be read"() {
    given:
      captureListener()
      def down = true
      redis.onGet = { key -> if (down) throw new RuntimeException("connection refused") }
      redis.otherProcess = { if (down) throw new RuntimeException("connection refused"); false }
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
    when:
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    then:
      redis.writes == 0
    when: "Redis is back, and the next refresh reaches it"
      down = false
      s.refreshIfChanged()
    then:
      storedVersions() == [ling: 1L, orm: 1L]
    when: "it is written once"
      s.refreshIfChanged()
    then:
      redis.writes == 1
  }

  def "a write given up once Redis has been read is not written by a refresh, only by the next update"() {
    given:
      captureListener()
      inRedis([feature(lingId, "ling", 1)])
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
      def down = true
      redis.otherProcess = { if (down) throw new RuntimeException("connection refused"); false }
    when:
      registered.updateFeatures([feature(lingId, "ling", 2)], "featurehub-edge")
      down = false
      s.refreshIfChanged()
    then:
      redis.writes == 0
  }

  def "store-never-filled: Redis was empty, and FeatureHub's set could not be written: each refresh writes it as it is by then, until that works"() {
    given: "Redis is empty when the store attaches, and FeatureHub's set cannot be written"
      captureListener()
      def down = true
      redis.otherProcess = { if (down) throw new RuntimeException("connection refused"); false }
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    when: "a refresh while writing still fails, and a newer ling and orm's deletion are given up too"
      s.refreshIfChanged()
      registered.updateFeature(feature(lingId, "ling", 2), "featurehub-edge")
      registered.deleteFeature(feature(ormId, "orm", 2), "featurehub-edge")
    then:
      redis.writes == 0
      redis.values[dataKey] == null
    when: "writing works again"
      down = false
      s.refreshIfChanged()
    then: "the set is written as it is by then"
      storedVersions() == [ling: 2L]
      redis.writes == 1
    when: "Redis is emptied after that"
      redis.values.clear()
      s.refreshIfChanged()
    then: "a refresh writes nothing"
      redis.writes == 1
      redis.values[dataKey] == null
  }

  def "store-never-filled: another process stores its features first: they are loaded, nothing is written, and nothing is removed"() {
    given:
      captureListener()
      def down = true
      redis.otherProcess = { if (down) throw new RuntimeException("connection refused"); false }
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
      List<FeatureState> loaded = null
    when: "another process stores a newer ling and kwong-pastry, without orm, before the refresh"
      down = false
      inRedis([feature(lingId, "ling", 3), feature(pastryId, "kwong-pastry", 1)])
      def before = redis.values[dataKey]
      s.refreshIfChanged()
    then: "the store is unchanged, and the repository has the newer ling, kwong-pastry and still orm"
      1 * repo.updateFeatures(_, "redis-store") >> { args -> loaded = args[0] }
      redis.writes == 0
      redis.values[dataKey] == before
      loaded.collectEntries { [(it.key): it.version] } == [ling: 3L, "kwong-pastry": 1L, orm: 1L]
    when: "Redis is emptied, and a refresh runs"
      redis.values.clear()
      s.refreshIfChanged()
    then:
      redis.writes == 0
  }

  def "store-never-filled: with only a single feature from FeatureHub nothing is written"() {
    given:
      captureListener()
      def s = store()
    when:
      registered.updateFeature(feature(lingId, "ling", 1), "featurehub-edge")
      s.refreshIfChanged()
    then:
      redis.writes == 0
  }

  def "store-never-filled: a write that read another process's features and then failed counts as having seen features there"() {
    given: "Redis is empty when the store attaches"
      captureListener()
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
    when: "another process stores tofu, and FeatureHub's set is written after reading it, and fails"
      inRedis([feature(pastryId, "tofu", 1)])
      redis.otherProcess = { throw new RuntimeException("connection refused") }
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    then:
      redis.writes == 0
    when: "the store is emptied, writing works again, and a refresh runs"
      redis.values.clear()
      redis.otherProcess = { false }
      s.refreshIfChanged()
    then: "nothing is written: features have been seen there, and one may have been deleted"
      redis.writes == 0
      redis.values[dataKey] == null
  }

  def "store-first-write-keeps-others: the first write was given up, and another process then stored ling, orm and tofu: all three are kept (#firstRead)"() {
    given: "Redis is empty, and FeatureHub's set of ling and orm cannot be written"
      captureListener()
      def down = true
      redis.otherProcess = { if (down) throw new RuntimeException("connection refused"); false }
      if (firstRead == "the first read fails") redis.onGet = { key -> if (down) throw new RuntimeException("connection refused") }
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
      List<FeatureState> loaded = null
    when: "another process stores ling, orm and tofu, and Redis works again"
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1), feature(pastryId, "tofu", 1)])
      down = false
      s.refreshIfChanged()
    then: "the store has all three, and the repository is given tofu"
      (1.._) * repo.updateFeatures(_, "redis-store") >> { args -> loaded = args[0] }
      storedVersions() == [ling: 1L, orm: 1L, tofu: 1L]
      loaded.collect { it.key }.sort() == ["ling", "orm", "tofu"]
    where:
      firstRead << ["the first read finds nothing", "the first read fails"]
  }

  def "store-first-write-keeps-others: another process stores tofu alone between two attempts of the first write: all three are kept"() {
    given: "Redis is empty"
      captureListener()
      store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(3).build())
      def attempts = 0
      redis.otherProcess = {
        if (attempts++ == 0) { inRedis([feature(pastryId, "tofu", 1)]); throw new RuntimeException("connection refused") }
        false
      }
    when:
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    then:
      storedVersions() == [ling: 1L, orm: 1L, tofu: 1L]
  }

  def "redis-refresh-keeps-renames: ling renamed to lingling as a single feature, before any full set, stays renamed after a refresh"() {
    given: "Redis has ling at version 1, and FeatureHub sends it alone at version 1 as lingling"
      captureListener()
      inRedis([feature(lingId, "ling", 1, "kwong pastry")])
      def s = store()
      registered.updateFeature(feature(lingId, "lingling", 1, "kwong pastry"), "featurehub-edge")
      List<FeatureState> loaded = null
    when: "another process writes a newer orm, and a refresh runs"
      inRedis([feature(lingId, "ling", 1, "kwong pastry"), feature(ormId, "orm", 2)])
      s.refreshIfChanged()
    then: "the repository has orm, and lingling: ling has no value"
      1 * repo.updateFeatures(_, "redis-store") >> { args -> loaded = args[0] }
      loaded.collectEntries { [(it.key): it.version] } == [lingling: 1L, orm: 2L]
    when: "Redis is emptied, and orm changes"
      redis.values.clear()
      registered.updateFeature(feature(ormId, "orm", 3), "featurehub-edge")
    then: "lingling is written, not ling"
      storedVersions() == [lingling: 1L, orm: 3L]
  }

  def "store-never-filled: a stored [] read by a write that then failed counts as features seen"() {
    given:
      captureListener()
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
    when:
      inRedis([])
      redis.otherProcess = { throw new RuntimeException("connection refused") }
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
      redis.values.clear()
      redis.otherProcess = { false }
      s.refreshIfChanged()
    then:
      redis.writes == 0
      redis.values[dataKey] == null
  }

  def "store-never-filled: emptied after a failed write saw a newer ling, the next single update writes that ling back, not FeatureHub's older one"() {
    given: "Redis is empty when the store attaches"
      captureListener()
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
    when: "another process stores ling at version 3, and FeatureHub's set with ling at 1 reads it and fails"
      inRedis([feature(lingId, "ling", 3), feature(pastryId, "tofu", 1)])
      redis.otherProcess = { throw new RuntimeException("connection refused") }
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    and: "the store is emptied, writing works, and FeatureHub sends a newer orm"
      redis.values.clear()
      redis.otherProcess = { false }
      s.refreshIfChanged()
      registered.updateFeature(feature(ormId, "orm", 2), "featurehub-edge")
    then: "what was seen is written, with what is newer from FeatureHub"
      storedVersions() == [ling: 3L, orm: 2L, tofu: 1L]
  }

  def "store-first-write-keeps-others: a try read another process's features and failed, and the store was emptied: the next refresh still writes the set"() {
    given: "Redis cannot be read as the store attaches"
      captureListener()
      def down = true
      redis.onGet = { key -> if (down) throw new RuntimeException("connection refused") }
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
    when: "FeatureHub's set is written after reading another process's tofu, and fails"
      inRedis([feature(pastryId, "tofu", 1)])
      redis.otherProcess = { throw new RuntimeException("connection refused") }
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    and: "the store is emptied, and Redis works again"
      redis.values.clear()
      redis.otherProcess = { false }
      down = false
      s.refreshIfChanged()
    then: "the set is written, with all of FeatureHub's features"
      storedVersions().subMap(["ling", "orm"]) == [ling: 1L, orm: 1L]
  }

  def "redis-refresh-keeps-renames: ling renamed to lingling, sent alone while the store first reads Redis, is not undone by the first load"() {
    given: "Redis has ling at version 1"
      inRedis([feature(lingId, "ling", 1, "kwong pastry")])
      captureListener()
      Thread featureHub = null
      redis.onGet = { String key ->
        if (key == shaKey && featureHub == null) {
          featureHub = fromFeatureHub {
            registered?.updateFeature(feature(lingId, "lingling", 1, "kwong pastry"), "featurehub-edge")
          }
        }
      }
      List<FeatureState> loaded = null
    when:
      store()
      featureHub.join(5000)
    then: "the repository is given lingling, never ling"
      (0.._) * repo.updateFeatures(_, "redis-store") >> { args -> loaded = args[0] }
      loaded.collect { it.key } == ["lingling"]
  }

  def "on_update: ling sent again alone at the same version, now locked, replaces the known copy, which is what fills an empty store"() {
    given: "Redis is empty, and FeatureHub's set cannot be written"
      captureListener()
      def down = true
      redis.otherProcess = { if (down) throw new RuntimeException("connection refused"); false }
      def s = store(RedisSessionStoreOptions.builder().backoffTimeoutMs(0).retryUpdateCount(2).build())
      registered.updateFeatures([feature(lingId, "ling", 1), feature(ormId, "orm", 1)], "featurehub-edge")
    when: "ling comes again at version 1, locked, and writing then works"
      registered.updateFeature(feature(lingId, "ling", 1).l(true), "featurehub-edge")
      down = false
      s.refreshIfChanged()
    then: "the locked copy is written"
      stored().find { it.id == lingId }.l
  }

  def "on_update: ling sent again alone at the same version does not replace the stored copy"() {
    given:
      captureListener()
      inRedis([feature(lingId, "ling", 1), feature(ormId, "orm", 1)])
      store()
    when:
      registered.updateFeature(feature(lingId, "ling", 1).l(true), "featurehub-edge")
    then:
      redis.writes == 0
      !stored().find { it.id == lingId }.l
  }
}
