package io.featurehub.sdk.redis

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.FeatureSetSha
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.TimeUnit

/**
 * feature-store.yaml read_only.configuration.needs: the shared store counts as attached last whatever order the
 * application creates the stores in. A store loads as it is created, so a YAML store created after the Redis store
 * sends its full set second, and the Redis store then gives the repository the features it last read again.
 */
class ReadOnlyStoreOrderSpec extends Specification {
  static final String ENV = '0d6f9b3e-8f3a-4a8e-9c6d-3a5b1e2f4c7d'
  static final String DATA_KEY = "featurehub_${ENV}"

  def mapper = new Jackson2ObjectMapper()
  def redis = new RedisSessionStoreSpec.FakeRedis()
  EdgeFeatureHubConfig config
  RedisSessionStore store

  def cleanup() {
    config?.close()
  }

  private static FeatureState feature(String key, long version, Object value) {
    new FeatureState().id(UUID.randomUUID()).key(key).version(version).l(false)
      .type(value instanceof Boolean ? FeatureValueType.BOOLEAN : FeatureValueType.STRING).value(value)
  }

  private static boolean eventually(Closure<Boolean> check) {
    def until = System.currentTimeMillis() + 5000
    while (!check() && System.currentTimeMillis() < until) {
      Thread.sleep(20)
    }
    return check()
  }

  def "read-only-last: a YAML store created after the Redis store leaves the Redis features, and nothing is written"() {
    given:
      def stored = [feature('ling', 2, true), feature('orm', 1, 'omu&co')]
      redis.values[DATA_KEY] = mapper.writeValueAsString(stored)
      redis.values[DATA_KEY + '_sha'] = FeatureSetSha.sha(stored)
      config = EdgeFeatureHubConfig.readOnly("default/${ENV}/ling*orm")
    when: "the Redis store, then the YAML store (LocalYamlFeatureStore sends its file's features as this full set)"
      store = new RedisSessionStore(redis, config, RedisSessionStoreOptions.builder().refreshTimeoutSeconds(300).build())
      config.internalRepository.updateFeatures([feature('kwong-pastry', 0, 'mango'), feature('ling', 0, false)],
        'local-yaml-store')
    then:
      config.waitForReady(1, TimeUnit.SECONDS)
      eventually {
        def ctx = config.newContext()
        ctx.feature('ling').flag == true && ctx.feature('orm').string == 'omu&co' && !ctx.feature('kwong-pastry').exists()
      }
      redis.writes == 0
      redis.commands.every { it in ['GET', 'MGET'] }
  }

  def "read_only.repository.full_sets: the stored set wins over another store's higher version, and replaces a feature made again"() {
    given:
      def lingId = UUID.randomUUID()
      def stored = [feature('ling', 2, true).id(lingId)]
      redis.values[DATA_KEY] = mapper.writeValueAsString(stored)
      redis.values[DATA_KEY + '_sha'] = FeatureSetSha.sha(stored)
      config = EdgeFeatureHubConfig.readOnly("default/${ENV}/ling*orm")
      store = new RedisSessionStore(redis, config, RedisSessionStoreOptions.builder().refreshTimeoutSeconds(300).build())
    when: "a store created later holds a higher version"
      config.internalRepository.updateFeatures([feature('ling', 5, false).id(lingId)], 'snapshot-store')
    then:
      eventually { config.newContext().feature('ling').flag == true }
    when: "ling is deleted and made again, with a new id and a low version"
      def remade = [feature('ling', 1, false)]
      redis.values[DATA_KEY] = mapper.writeValueAsString(remade)
      redis.values[DATA_KEY + '_sha'] = FeatureSetSha.sha(remade)
      store.refreshIfChanged()
    then:
      eventually { config.newContext().feature('ling').flag == false }
      redis.writes == 0
  }
}
