package io.featurehub.client

import spock.lang.Specification

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** featurehub-protocol.yaml encoding.evaluation_context */
class EvaluationContextMapperSpec extends Specification {
  def "targetingKey or userkey, in any case, becomes userkey and comes first; well-known names are lowercased"() {
    expect:
      EvaluationContextMapper.map([Shop: 'omu&co', COUNTRY: 'thailand', TargetingKey: 'ling', fhubWhenActive: 'x']) ==
        [userkey: ['ling'], Shop: ['omu&co'], country: ['thailand'], fhubWhenActive: ['x']]
      EvaluationContextMapper.map([UserKey: 'orm']).keySet().toList() == ['userkey']
  }

  def "null values are skipped, lists are one string per element"() {
    expect:
      EvaluationContextMapper.map([gone: null, tags: ['tofu', null, 'juad'], beta: true]) ==
        [tags: ['tofu', 'juad'], beta: ['true']]
      EvaluationContextMapper.map(null) == [:]
  }

  def "an object, or a list holding one, is an invalid context"() {
    when:
      EvaluationContextMapper.map(context)
    then:
      thrown(InvalidContextException)
    where:
      context << [[shop: [name: 'kwong pastry']], [shops: [[name: 'kwong pastry']]], [shop: new Object()]]
  }

  def "wire values: a number as JavaScript writes it"() {
    expect:
      EvaluationContextMapper.wireValue('n', value) == text
    where:
      value                       || text
      3.0d                        || '3'
      0.5d                        || '0.5'
      3                           || '3'
      12345678901L                || '12345678901'
      Double.NaN                  || 'NaN'
      Double.POSITIVE_INFINITY    || 'Infinity'
      Double.NEGATIVE_INFINITY    || '-Infinity'
      1e21d                       || '1e+21'
      1.5e-7d                     || '1.5e-7'
      0.0001d                     || '0.0001'
      123456789.25d               || '123456789.25'
      new BigDecimal('2.50')      || '2.5'
      -0.0d                       || '0'
  }

  def "wire values: a date-time is UTC to the second, the fraction truncated"() {
    expect:
      EvaluationContextMapper.wireValue('d', value) == '2026-11-17T02:47:28Z'
    where:
      value << [
        Instant.parse('2026-11-17T02:47:28.999Z'),
        OffsetDateTime.of(2026, 11, 17, 15, 47, 28, 500, ZoneOffset.ofHours(13)),
        Date.from(Instant.parse('2026-11-17T02:47:28.100Z')),
      ]
  }

  def "the header the snapshot sha uses drops null and empty attributes, as contextSha does"() {
    expect:
      FeatureStateUtils.generateXFeatureHubHeaderFromMap(EvaluationContextMapper.map([version: 3.0d, beta: true, ratio: 0.5d])) ==
        'beta=true,ratio=0.5,version=3'
      FeatureStateUtils.generateXFeatureHubHeaderFromMap(EvaluationContextMapper.map([userkey: 'fred', empty: [], gone: null])) ==
        'userkey=fred'
  }
}
