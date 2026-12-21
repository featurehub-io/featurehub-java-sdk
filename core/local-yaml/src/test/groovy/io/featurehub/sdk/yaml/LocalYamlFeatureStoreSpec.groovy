package io.featurehub.sdk.yaml

import io.featurehub.client.FeatureHubConfig
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType

import java.math.BigDecimal

class LocalYamlFeatureStoreSpec extends YamlSpecBase {
  FeatureHubConfig config = Mock()

  def setup() {
    config.getInternalRepository() >> internalRepo
  }

  def "does nothing when config is closed (getInternalRepository returns null)"() {
    given:
      config.getInternalRepository() >> null
    when:
      new LocalYamlFeatureStore(config, '/no/such/file.yaml')
    then:
      0 * internalRepo.updateFeatures(_, _)
  }

  def "does nothing when yaml file does not exist"() {
    when:
      new LocalYamlFeatureStore(config, '/no/such/file.yaml')
    then:
      0 * internalRepo.updateFeatures(_, _)
  }

  def "does nothing when flagValues map is missing from yaml"() {
    given:
      def f = yamlWith('empty.yaml', "someOtherKey: value\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      0 * internalRepo.updateFeatures(_, _)
  }

  def "loads boolean flag"() {
    given:
      def f = yamlWith('bool.yaml', "flagValues:\n  myFlag: true\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        fs.size() == 1 &&
        fs[0].key == 'myFlag' &&
        fs[0].type == FeatureValueType.BOOLEAN &&
        fs[0].value == Boolean.TRUE &&
        fs[0].version == 0L &&
        fs[0].l == false
      }, 'local-yaml-store')
  }

  def "loads string flag"() {
    given:
      def f = yamlWith('str.yaml', "flagValues:\n  greeting: hello\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        fs.size() == 1 &&
        fs[0].key == 'greeting' &&
        fs[0].type == FeatureValueType.STRING &&
        fs[0].value == 'hello'
      }, 'local-yaml-store')
  }

  def "loads number flags as BigDecimal"() {
    given:
      def f = yamlWith('num.yaml', "flagValues:\n  count: 42\n  ratio: 3.14\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        def byKey = fs.collectEntries { [it.key, it] }
        byKey['count'].type == FeatureValueType.NUMBER &&
        byKey['count'].value == new BigDecimal('42') &&
        byKey['ratio'].type == FeatureValueType.NUMBER &&
        (byKey['ratio'].value as BigDecimal).compareTo(new BigDecimal('3.14')) == 0
      }, 'local-yaml-store')
  }

  def "string 'true'/'false' is detected as BOOLEAN"() {
    given:
      def f = yamlWith('bool-str.yaml', "flagValues:\n  t: 'true'\n  fa: 'false'\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        def byKey = fs.collectEntries { [it.key, it] }
        byKey['t'].type == FeatureValueType.BOOLEAN &&
        byKey['t'].value == Boolean.TRUE &&
        byKey['fa'].type == FeatureValueType.BOOLEAN &&
        byKey['fa'].value == Boolean.FALSE
      }, 'local-yaml-store')
  }

  def "null value is detected as STRING with null value"() {
    given:
      def f = yamlWith('null.yaml', "flagValues:\n  k:\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        fs[0].type == FeatureValueType.STRING &&
        fs[0].value == null
      }, 'local-yaml-store')
  }

  def "map value is detected as JSON and serialized"() {
    given:
      def f = yamlWith('json.yaml', "flagValues:\n  cfg:\n    x: 1\n    y: 2\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        fs[0].type == FeatureValueType.JSON &&
        fs[0].value instanceof String
      }, 'local-yaml-store')
  }

  def "list value is detected as JSON and serialized"() {
    given:
      def f = yamlWith('list.yaml', "flagValues:\n  items:\n    - a\n    - b\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        fs[0].type == FeatureValueType.JSON &&
        fs[0].value instanceof String
      }, 'local-yaml-store')
  }

  def "all features use the environmentId from the config"() {
    given:
      def envId = UUID.randomUUID()
      config.getEnvironmentId() >> envId
      def f = yamlWith('multi.yaml', "flagValues:\n  a: true\n  b: 'hello'\n  c: 42\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        fs.size() == 3 &&
        fs.every { it.environmentId == envId }
      }, 'local-yaml-store')
  }

  def "keyToId produces deterministic UUID for the same key"() {
    expect:
      LocalYamlFeatureStore.keyToId('myFeature') == LocalYamlFeatureStore.keyToId('myFeature')
  }

  def "keyToId produces different UUIDs for different keys"() {
    expect:
      LocalYamlFeatureStore.keyToId('featureA') != LocalYamlFeatureStore.keyToId('featureB')
  }

  def "feature id is the deterministic UUID derived from the key"() {
    given:
      def f = yamlWith('id-check.yaml', "flagValues:\n  knownKey: true\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        fs[0].id == LocalYamlFeatureStore.keyToId('knownKey')
      }, 'local-yaml-store')
  }

  def "uses default filename when none provided and file does not exist"() {
    when:
      new LocalYamlFeatureStore(config)
    then:
      0 * internalRepo.updateFeatures(_, _)
  }

  def "yaml-ids: a feature's id is a UUID beginning with the first 8 hex digits of SHA-256 of its key"() {
    expect:
      LocalYamlFeatureStore.keyToId(key).toString().startsWith(id)
    where:
      key            | id
      'my-feature'   | 'fe6e9d24'
      'alpha'        | '8ed3f6ad'
      'kwong-pastry' | '51a62218'
  }

  def "a whole-number float in the file is a whole number"() {
    given:
      def f = yamlWith('whole.yaml', "flagValues:\n  abu-chicken-kwong: 3.0\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        fs[0].type == FeatureValueType.NUMBER && fs[0].value.toString() == '3'
      }, 'local-yaml-store')
  }

  def "a value that can't be turned into JSON has no value"() {
    given:
      def f = yamlWith('cfg.yaml', "flagValues:\n  omu: {shop: 'omu&co'}\n")
      def failing = Mock(io.featurehub.javascript.JavascriptObjectMapper)
      def repo = Mock(io.featurehub.client.InternalFeatureRepository)
      def cfg = Mock(FeatureHubConfig)
      cfg.getInternalRepository() >> repo
      repo.getJsonObjectMapper() >> failing
      failing.writeValueAsString(_) >> { throw new RuntimeException("no") }
    when:
      new LocalYamlFeatureStore(cfg, f.absolutePath)
    then:
      1 * repo.updateFeatures({ List<FeatureState> fs -> fs[0].type == FeatureValueType.JSON && fs[0].value == null }, 'local-yaml-store')
  }

  def "a JSON feature keeps its empty and null values"() {
    given:
      def f = yamlWith('empties.yaml', 'flagValues:\n  ling-orm: {shop: "", tags: [], menu: {}, chago: ~, name: tofu, "omu&co": [1, "", ~]}\n')
      def config = new io.featurehub.client.EdgeFeatureHubConfig()
      new LocalYamlFeatureStore(config, f.absolutePath)
      def interceptor = new LocalYamlValueInterceptor(config, f.absolutePath)
      def expected = '{"shop":"","tags":[],"menu":{},"chago":null,"name":"tofu","omu&co":[1,"",null]}'
    expect:
      io.featurehub.client.utils.Conversion.toTypedValue(FeatureValueType.JSON,
        [shop: '', tags: []], 'ling-orm', config.internalRepository) == '{"shop":"","tags":[]}'
      config.repository.feature('ling-orm').rawJson == expected
    cleanup:
      interceptor?.close()
      config?.close()
  }

  def "a number no feature can hold (#yaml) has no value, and the other features still load"() {
    given:
      def f = yamlWith('nan.yaml', "flagValues:\n  always-wonder: $yaml\n  chago: 42\n")
    when:
      new LocalYamlFeatureStore(config, f.absolutePath)
    then:
      1 * internalRepo.updateFeatures({ List<FeatureState> fs ->
        fs*.key == ['always-wonder', 'chago'] && fs*.type == [FeatureValueType.NUMBER] * 2 &&
          fs[0].value == null && fs[1].value == 42
      }, LocalYamlFeatureStore.SOURCE)
    where:
      yaml << ['.nan', '.inf', '-.inf']
  }
}
