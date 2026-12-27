package io.featurehub.client.snapshot

import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureRolloutStrategy
import io.featurehub.sse.model.FeatureRolloutStrategyAttribute
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.RolloutStrategyAttributeConditional
import io.featurehub.sse.model.RolloutStrategyFieldType
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

/** feature-snapshot-protocol.yaml encoding.feature_snapshot.decoding */
class FeatureSnapshotSpec extends Specification {
  def mapper = new Jackson2ObjectMapper()
  static String ling = '{"id":"00000000-0000-4000-8000-00000000000a","key":"ling","l":false,"version":2,"type":"STRING","value":"kwong pastry"}'

  def "an object with features and a sha, or a bare array without one"() {
    when:
      def withSha = FeatureSnapshot.decode(mapper, '{"sha":"abc","features":[' + ling + ']}')
      def bare = FeatureSnapshot.decode(mapper, '[' + ling + ']')
      def notString = FeatureSnapshot.decode(mapper, '{"sha":12,"features":[]}')
    then:
      withSha.sha == 'abc'
      withSha.features*.key == ['ling']
      withSha.features[0].value == 'kwong pastry'
      bare.sha == null
      bare.features[0].type == FeatureValueType.STRING
      notString.sha == null
  }

  def "an already decoded snapshot is accepted"() {
    expect:
      FeatureSnapshot.decode(mapper, (Object) [features: [mapper.readValue(ling, Map)]]).features*.key == ['ling']
  }

  def "anything else is a format error, and a version is never defaulted"() {
    when:
      FeatureSnapshot.decode(mapper, body)
    then:
      thrown(SnapshotFormatException)
    where:
      body << [
        'not json', '12', 'null', '{"sha":"abc"}', '{"features":{}}', '<html>always wonder</html>',
        '[{"id":"00000000-0000-4000-8000-00000000000a","key":"ling","type":"STRING"}]',
        '[{"id":"00000000-0000-4000-8000-00000000000a","key":"ling","version":null,"type":"STRING"}]',
        '[{"id":"00000000-0000-4000-8000-00000000000a","key":"ling","version":1,"type":"TOFU"}]',
        '[{"key":"ling","version":1,"type":"STRING"}]',
        '[12]',
        // a version that is not a number refuses the whole snapshot, the valid feature beside it too (2.5.1)
        '[' + ling + ',{"id":"00000000-0000-4000-8000-00000000000b","key":"orm","version":"kwong","type":"STRING"}]',
        '[' + ling + ',{"id":"00000000-0000-4000-8000-00000000000b","key":"orm","version":"5","type":"STRING"}]',
      ]
  }

  def "snapshot-roundtrip: decode(encode(snapshot)) has the same features and sha"() {
    given:
      def features = [new FeatureState().id(UUID.fromString('00000000-0000-4000-8000-00000000000b')).key('orm')
                        .version(3).l(true).type(FeatureValueType.BOOLEAN).value(true)]
    when:
      def back = FeatureSnapshot.decode(mapper, new FeatureSnapshot('sha-orm', features).toJson(mapper))
    then:
      back.sha == 'sha-orm'
      back.features == features
  }

  def "an empty string is a value: it survives encoding, in a feature and in its strategies"() {
    given:
      def features = [new FeatureState().id(UUID.fromString('00000000-0000-4000-8000-00000000000c')).key('kwong pastry')
                        .version(4).l(false).type(FeatureValueType.STRING).value('')
                        .strategies([new FeatureRolloutStrategy().id('juad').value('')
                                       .attributes([new FeatureRolloutStrategyAttribute().conditional(RolloutStrategyAttributeConditional.EQUALS)
                                                      .fieldName('userkey').type(RolloutStrategyFieldType.STRING).values(['orm'])])])]
    when:
      def json = new FeatureSnapshot('sha-kwong', features).toJson(mapper)
      def back = FeatureSnapshot.decode(mapper, json)
    then:
      json.contains('"value":""')
      back.features[0].value == ''
      back.features[0].strategies[0].value == ''
      back.features == features
  }

  def "a feature with no value has none in the JSON"() {
    when:
      def json = new FeatureSnapshot(null, [new FeatureState().id(UUID.fromString('00000000-0000-4000-8000-00000000000d'))
                                              .key('uni').version(1).type(FeatureValueType.STRING)]).toJson(mapper)
    then:
      !json.contains('"value"')
      FeatureSnapshot.decode(mapper, json).features[0].value == null
  }

  def "ids that are not UUIDs, as another SDK's local features have, are replaced with the same UUID each time"() {
    given:
      def json = '[{"id":"fe6e9d24","key":"always-wonder","version":0,"type":"NUMBER","value":42,"environmentId":"a1b2c3"},' +
        '{"id":"51a62218","key":"kwong-pastry","version":0,"type":"STRING","value":""},' + ling + ']'
    when:
      def first = FeatureSnapshot.decode(mapper, json).features
      def second = FeatureSnapshot.decode(mapper, json).features
    then:
      first*.key == ['always-wonder', 'kwong-pastry', 'ling']
      first[1].value == ''
      first*.id == second*.id
      first*.id.toSet().size() == 3
      first[2].id == UUID.fromString('00000000-0000-4000-8000-00000000000a')
  }
}
