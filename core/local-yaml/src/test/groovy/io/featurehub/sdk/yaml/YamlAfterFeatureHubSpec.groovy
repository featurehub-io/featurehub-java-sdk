package io.featurehub.sdk.yaml

import io.featurehub.client.ClientFeatureRepository
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.FeatureListener
import io.featurehub.client.RawUpdateFeatureListener
import io.featurehub.client.Readiness
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Path
import java.util.concurrent.ExecutorService

/**
 * feature-store.yaml 1.9.0 yaml.store.after_featurehub (yaml-after-featurehub): a YAML store created once FeatureHub
 * has sent a full set, whatever the context, is ignored. A failure alone is not a full set.
 */
class YamlAfterFeatureHubSpec extends Specification {
  @TempDir Path tempDir
  ClientFeatureRepository repo
  FeatureHubConfig config = Mock()
  UUID envId = UUID.fromString("a1b2c3d4-0000-4000-8000-0000000000aa")
  RawUpdateFeatureListener raw = Mock()
  int told = 0
  int changed = 0
  File file

  def setup() {
    def executor = Mock(ExecutorService) // run everything at once, in this thread
    executor.execute(_) >> { Runnable r -> r.run() }
    repo = new ClientFeatureRepository(executor)
    config.getInternalRepository() >> repo
    config.getEnvironmentId() >> envId
    file = tempDir.resolve("featurehub-features.yaml").toFile()
    file.text = "flagValues:\n  kwong-pastry: mango\n  keep-silent: true\n"
  }

  def featureHubSet() {
    repo.updateFeatures([new FeatureState().id(UUID.randomUUID()).environmentId(envId).key("kwong-pastry").version(3)
                           .l(false).type(FeatureValueType.STRING).value("taro")], "featurehub-edge")
  }

  def listen() {
    repo.registerRawUpdateFeatureListener(raw)
    repo.getFeat("kwong-pastry").addListener({ told++ } as FeatureListener)
    repo.getFeat("keep-silent").addListener({ told++ } as FeatureListener)
    repo.registerNewFeatureStateAvailable({ changed++ })
    told = 0
    changed = 0
  }

  def "a YAML store created after FeatureHub's full set changes nothing and tells no one"() {
    given:
      featureHubSet()
      listen()
    when:
      new LocalYamlFeatureStore(config, file.absolutePath)
    then:
      repo.getFeat("kwong-pastry").string == "taro"
      !repo.getFeat("keep-silent").exists()
      told == 0
      changed == 0
      0 * raw._
      repo.readiness == Readiness.Ready
  }

  def "the same while the one user's change of plan is awaited: readiness stays Stale"() {
    given:
      repo.currentContext("plan=free")
      featureHubSet()
      repo.currentContext("plan=paid")
      repo.contextChanging()
      listen()
    when:
      new LocalYamlFeatureStore(config, file.absolutePath)
    then:
      repo.getFeat("kwong-pastry").string == "taro"
      !repo.getFeat("keep-silent").exists()
      told == 0
      changed == 0
      repo.readiness == Readiness.Stale
  }

  // read-only mode: the shared store is the only source, and gives its sets forced (read_only.repository.full_sets)
  def sharedStoreSet() {
    repo.updateFeatures([new FeatureState().id(UUID.randomUUID()).environmentId(envId).key("kwong-pastry").version(3)
                           .l(false).type(FeatureValueType.STRING).value("taro")], true, "redis-store")
  }

  def "read-only-yaml-after-store: a YAML store created after the shared store's features were loaded changes nothing"() {
    given:
      sharedStoreSet()
      listen()
    when:
      new LocalYamlFeatureStore(config, file.absolutePath)
    then:
      repo.getFeat("kwong-pastry").string == "taro"
      !repo.getFeat("keep-silent").exists()
      told == 0
      changed == 0
      0 * raw._
  }

  def "read-only-yaml-after-store: a YAML set with a higher version, after the shared store's, changes nothing"() {
    given:
      sharedStoreSet()
      listen()
    when:
      repo.updateFeatures([new FeatureState().id(UUID.randomUUID()).environmentId(envId).key("kwong-pastry").version(9)
                             .l(false).type(FeatureValueType.STRING).value("mango")], "local-yaml-store")
    then:
      repo.getFeat("kwong-pastry").string == "taro"
      told == 0
      changed == 0
      0 * raw._
  }

  def "read-only-yaml-after-store: a YAML store created first is used until the shared store's features are loaded"() {
    when:
      new LocalYamlFeatureStore(config, file.absolutePath)
    then:
      repo.getFeat("kwong-pastry").string == "mango"
      repo.getFeat("keep-silent").flag
    when:
      sharedStoreSet()
    then:
      repo.getFeat("kwong-pastry").string == "taro"
      !repo.getFeat("keep-silent").exists()
  }

  def "after a rejected key with no features, the file's are used"() {
    given:
      repo.notify(SSEResultState.FAILURE, "featurehub-edge")
    when:
      new LocalYamlFeatureStore(config, file.absolutePath)
    then:
      repo.getFeat("kwong-pastry").string == "mango"
      repo.getFeat("keep-silent").flag
  }
}
