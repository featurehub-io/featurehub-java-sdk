package io.featurehub.sdk.yaml

import io.featurehub.client.ClientFeatureRepository
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.Readiness
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Path
import java.util.concurrent.ExecutorService

/**
 * feature-store.yaml yaml.pairing (yaml-pairing): the store creates the flags, the interceptor supplies their values
 * and picks up edits, and FeatureHub's features replace the store's.
 */
class YamlPairingSpec extends Specification {
  @TempDir Path tempDir
  ClientFeatureRepository repo
  FeatureHubConfig config = Mock()
  UUID envId = UUID.fromString("a1b2c3d4-0000-4000-8000-0000000000aa")

  def setup() {
    def executor = Mock(ExecutorService) // run everything at once, in this thread
    executor.execute(_) >> { Runnable r -> r.run() }
    repo = new ClientFeatureRepository(executor)
    config.getInternalRepository() >> repo
    config.getEnvironmentId() >> envId
    config.registerValueInterceptor(_ as io.featurehub.client.ExtendedFeatureValueInterceptor) >> { args ->
      repo.registerValueInterceptor(args[0]); config
    }
  }

  def "on start every flag in the file resolves, edits are picked up, and FeatureHub's features replace the store's"() {
    given:
      def f = tempDir.resolve("featurehub-features.yaml").toFile()
      f.text = "flagValues:\n  kwong-pastry: mango\n  keep-silent: true\n  always-wonder: 42\n  ling-orm: {shop: 'omu&co'}\n"
      def interceptor = new LocalYamlValueInterceptor(config, f.absolutePath)
    when: "the store loads"
      new LocalYamlFeatureStore(config, f.absolutePath)
    then: "the repository is ready and every flag resolves"
      repo.readiness == Readiness.Ready
      repo.getFeat("kwong-pastry").string == "mango"
      repo.getFeat("keep-silent").flag
      repo.getFeat("always-wonder").number == 42
      new Jackson2ObjectMapper().readMapValue(repo.getFeat("ling-orm").rawJson) == [shop: "omu&co"]
    when: "a value is edited"
      f.text = f.text.replace("mango", "char-siu")
      interceptor.loadFile()
    then:
      repo.getFeat("kwong-pastry").string == "char-siu"
    when: "FeatureHub's full set arrives, without keep-silent"
      repo.updateFeatures([
        new FeatureState().id(UUID.randomUUID()).environmentId(envId).key("kwong-pastry").version(0).l(false).type(FeatureValueType.STRING).value("taro"),
        new FeatureState().id(UUID.randomUUID()).environmentId(envId).key("always-wonder").version(3).l(false).type(FeatureValueType.NUMBER).value(7),
      ], "featurehub-edge")
    then: "the interceptor keeps overriding flags in both, and the flag only in the file is gone"
      repo.getFeat("kwong-pastry").string == "char-siu"
      repo.getFeat("always-wonder").number == 42
      !repo.getFeat("keep-silent").exists()
      !repo.getFeat("ling-orm").exists()
  }
}
