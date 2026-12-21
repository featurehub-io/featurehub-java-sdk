package io.featurehub.client.snapshot

import io.featurehub.client.EvaluationContextMapper
import io.featurehub.client.FeatureSetSha
import io.featurehub.client.FeatureStateUtils
import spock.lang.Specification

/** feature-snapshot-protocol.yaml encoding.snapshot_sha.test_vectors (snapshot-sha-vectors) */
class SnapshotShaSpec extends Specification {
  def "the spec's vectors reproduce"() {
    given:
      def featuresInput = features.collect { "${it[0]}:${it[1]}" }.join('|')
      def header = FeatureStateUtils.generateXFeatureHubHeaderFromMap(EvaluationContextMapper.map(context))
    expect:
      SnapshotSha.sha(featuresInput, form, header) == sha
    where:
      features                 | context                                 | form  || sha
      [['f1', 2], ['f2', 1]]   | [:]                                     | true  || '2eb34db18f7d62cee6c8dd3aa234034598a667982b8d9831bee7bba2c4c33852'
      [['f1', 2], ['f2', 1]]   | [:]                                     | false || 'e17b012d96433267fa3dc02316845226adbdb7d82bcb69f987617f178be3f482'
      [['f1', 2], ['f2', 1]]   | [country: 'nz']                         | true  || '5da6ce2616ad4cb03d94d3308a7557f2805d2de9624a63985ab267e449641876'
      [['f1', 2], ['f2', 1]]   | [userkey: 'fred', country: 'nz']        | true  || 'cb242c4861543ab43fff289ca2bb66b28e379bea6498e139b4f31b76f28e3f25'
      [['f1', 2], ['f2', 1]]   | [shop: ['a&b', 'c d']]                  | true  || '24cccad437b2d0f6ec32a627612c0186aed1d5642522c8fcdc2ae607cc2394b4'
      [['f1', 2], ['f2', 1]]   | [city: 'Zürich', greeting: 'สวัสดี']    | true  || 'c735f8a7f7147bdb607d0c7c84e837fbe5b586150a05a2bd24b84e715e4a7936'
      []                       | [userkey: 'fred']                       | true  || 'fa72395ce672552717d0f1124c506bee7489dfc1b08e0e68c7a13bb19ed3687a'
      []                       | [:]                                     | true  || '47b4f8c61e15e70436a1debf458dfa0a7d6450d96e8ab384e461f47a6addee8d'
      [['f1', 2], ['f2', 1]]   | [userkey: 'fred', empty: [], gone: null] | true || '75d6c29325aa18ac5255ca4b4d1513249d2d9dc74c5f494dc893884aa87def88'
  }

  def "neither form is ever the features' own SHA, and the ETag is the sha in quotes"() {
    given:
      def features = [new io.featurehub.sse.model.FeatureState().id(UUID.fromString('00000000-0000-4000-8000-00000000000a')).version(2)]
      def input = SnapshotSha.featuresInput(features)
    expect:
      SnapshotSha.sha(input, true, null) != FeatureSetSha.sha(features)
      SnapshotSha.sha(input, false, null) != FeatureSetSha.sha(features)
      SnapshotSha.etag('abc') == '"abc"'
  }
}
