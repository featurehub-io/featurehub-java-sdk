package io.featurehub.sdk.redis

import io.featurehub.client.ClientContext
import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.FeatureSetSha
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import redis.clients.jedis.Jedis
import redis.clients.jedis.JedisPool
import redis.clients.jedis.JedisPooled
import spock.lang.Requires
import spock.lang.Specification

import java.util.concurrent.TimeUnit

/**
 * feature-store.yaml read_only against a real Redis in a Docker container that this test stops and starts, so it only
 * runs when FEATUREHUB_REDIS_LIVE_CONTAINER names one (FEATUREHUB_REDIS_LIVE_PORT is its port). Its "reader" user, with
 * the password "ling-orm", may only GET, MGET and connect, for example:
 *
 * <pre>
 * docker run -d --name fh-java-ro-redis -p 6391:6379 redis:7-alpine redis-server \
 *   --user reader on '>ling-orm' '~*' resetchannels -@all +get +mget +ping +hello +auth '+client|setinfo' +select \
 *   --user default on nopass '~*' '&*' +@all
 * </pre>
 */
@Requires({ System.getenv('FEATUREHUB_REDIS_LIVE_CONTAINER') })
class RedisReadOnlyLiveSpec extends Specification {
  static final String container = System.getenv('FEATUREHUB_REDIS_LIVE_CONTAINER')
  static final int port = Integer.parseInt(System.getenv('FEATUREHUB_REDIS_LIVE_PORT') ?: '6379')
  static final String ENV = '0d6f9b3e-8f3a-4a8e-9c6d-3a5b1e2f4c7d'
  static final String API_KEY = "default/${ENV}/ling*orm"
  static final String DATA_KEY = "featurehub_${ENV}"

  def mapper = new Jackson2ObjectMapper()
  UUID lingId = UUID.randomUUID()
  UUID ormId = UUID.randomUUID()
  EdgeFeatureHubConfig config
  RedisSessionStore store
  // a JedisPool or JedisPooled, both of which close
  def reader

  def cleanup() {
    store?.close()
    config?.close()
    reader?.close()
  }

  private FeatureState feature(UUID id, String key, long version, boolean value) {
    new FeatureState().id(id).key(key).version(version).type(FeatureValueType.BOOLEAN).value(value).l(false)
  }

  /** the other process, with a FeatureHub connection, writing as a store that is not read-only does */
  private void write(List<FeatureState> features) {
    new Jedis('localhost', port).withCloseable { j ->
      j.set(DATA_KEY, mapper.writeValueAsString(features))
      j.set(DATA_KEY + '_sha', FeatureSetSha.sha(features))
    }
  }

  private String stored() {
    new Jedis('localhost', port).withCloseable { j -> j.get(DATA_KEY) }
  }

  private static boolean eventually(long seconds, Closure<Boolean> check) {
    def until = System.currentTimeMillis() + seconds * 1000
    while (System.currentTimeMillis() < until) {
      try {
        if (check()) return true
      } catch (Exception ignored) {
      }
      Thread.sleep(200)
    }
    return check()
  }

  private static void docker(String... args) {
    def p = (['docker'] + args.toList()).execute()
    p.waitFor(60, TimeUnit.SECONDS)
    assert p.exitValue() == 0
  }

  def "read-only against a real Redis: loads, never writes, keeps its features while Redis is down, and recovers (#client)"() {
    given:
      write([feature(lingId, 'ling', 1, true)])
      config = EdgeFeatureHubConfig.readOnly(API_KEY)
      def options = RedisSessionStoreOptions.builder().refreshTimeoutSeconds(1).build()
      if (client == 'JedisPool') {
        def pool = new JedisPool('localhost', port, 'reader', 'ling-orm')
        reader = pool
        store = new RedisSessionStore(pool, config, options)
      } else {
        def pooled = new JedisPooled('localhost', port, 'reader', 'ling-orm')
        reader = pooled
        store = new RedisSessionStore(pooled, config, options)
      }
    when: "read-only-loads"
      def ready = config.waitForReady(5, TimeUnit.SECONDS)
      ClientContext ctx = config.newContext().build().get()
    then:
      ready
      ctx.feature('ling').flag

    when: "read-only-never-writes: a feature the application gives the repository is not written"
      def before = stored()
      config.internalRepository.updateFeatures([feature(ormId, 'orm', 7, true)], 'featurehub-edge')
      config.internalRepository.updateFeature(feature(UUID.randomUUID(), 'kornaphat', 1, true), 'featurehub-edge')
      Thread.sleep(1500)
    then:
      stored() == before

    when: "read-only-refreshes"
      write([feature(lingId, 'ling', 2, false)])
    then:
      eventually(10) { !ctx.feature('ling').flag && !ctx.feature('orm').exists() }

    when: "read-only-keeps: Redis stopped for longer than the client goes on reconnecting"
      docker('stop', container)
      Thread.sleep(25_000)
    then:
      ctx.feature('ling').exists()
      !ctx.feature('ling').flag
      config.readiness.name() == 'Ready'

    when: "started again, a later change still arrives"
      docker('start', container)
      assert eventually(30) { new Jedis('localhost', port).withCloseable { it.ping() } == 'PONG' }
      write([feature(lingId, 'ling', 3, true), feature(ormId, 'orm', 1, true)])
    then:
      eventually(15) { ctx.feature('ling').flag && ctx.feature('orm').flag }

    where:
      client << ['JedisPool', 'JedisPooled']
  }
}
