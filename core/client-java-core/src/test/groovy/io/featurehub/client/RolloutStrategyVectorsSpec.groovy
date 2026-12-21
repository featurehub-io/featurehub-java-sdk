package io.featurehub.client

import io.featurehub.sse.model.FeatureRolloutStrategy
import io.featurehub.sse.model.FeatureRolloutStrategyAttribute
import io.featurehub.sse.model.RolloutStrategyAttributeConditional
import io.featurehub.sse.model.RolloutStrategyFieldType
import io.featurehub.strategies.matchers.JsValues
import io.featurehub.strategies.matchers.MatcherRegistry
import io.featurehub.strategies.percentage.PercentageMumurCalculator
import spock.lang.Specification
import spock.lang.Unroll

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ExecutorService

/**
 * The vectors written into featurehub-sdk-docs rollout-strategies.yaml (2.0.0) itself, which the golden fixture does
 * not cover: algorithm.attributes_match.vectors (lists), matchers.matcher_vectors, matchers.utc_vectors (run in a time
 * zone other than UTC, as golden_fixture.gaps asks) and algorithm.percentage_key_for.vectors.
 */
class RolloutStrategyVectorsSpec extends Specification {
  ClientFeatureRepository repo
  TimeZone original

  def setup() {
    def exec = [
      execute: { Runnable cmd -> cmd.run() },
      shutdownNow: { -> },
      isShutdown: { false }
    ] as ExecutorService

    repo = new ClientFeatureRepository(exec)
    original = TimeZone.getDefault()
    TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"))
  }

  def cleanup() {
    TimeZone.setDefault(original)
  }

  boolean evaluate(String type, String conditional, List values, List supplied, Clock clock = Clock.systemUTC()) {
    def strategy = new FeatureRolloutStrategy().id('s1').value('matched').attributes([
      new FeatureRolloutStrategyAttribute().fieldName('f')
        .type(RolloutStrategyFieldType.fromValue(type))
        .conditional(RolloutStrategyAttributeConditional.fromValue(conditional))
        .values(values)
    ])

    def ctx = new TestContext(repo, null)
    if (supplied != null) {
      ctx.attrs('f', supplied.collect { JsValues.toString(it) })
    }

    return new ApplyFeature(new PercentageMumurCalculator(), new MatcherRegistry(), clock)
      .applyFeature([strategy], 'key', 'fv1', ctx).matched
  }

  @Unroll
  def "lists: #type #conditional #values against #supplied is #result"() {
    expect:
      evaluate(type, conditional, values, supplied) == result
    where:
      type               | conditional  | values           | supplied                       || result
      'STRING'           | 'EXCLUDES'   | ['admin']        | ['admin', 'viewer']            || false
      'STRING'           | 'EXCLUDES'   | ['admin']        | ['viewer', 'editor']           || true
      'STRING'           | 'NOT_EQUALS' | ['nz']           | ['au', 'nz']                   || false
      'STRING'           | 'EQUALS'     | ['nz']           | ['au', 'nz']                   || true
      'STRING'           | 'EXCLUDES'   | ['admin']        | []                             || false
      'NUMBER'           | 'EQUALS'     | [5]              | ['abc', 5]                     || true
      'NUMBER'           | 'NOT_EQUALS' | [5]              | ['abc', 5]                     || false
      'NUMBER'           | 'NOT_EQUALS' | [5]              | ['abc', 6]                     || true
      'NUMBER'           | 'NOT_EQUALS' | [5]              | ['abc']                        || false
      'NUMBER'           | 'EXCLUDES'   | [5]              | [6, 7]                         || false
      'SEMANTIC_VERSION' | 'EXCLUDES'   | ['^1.0.0']       | ['2.0.0', '1.5.0']             || false
      'SEMANTIC_VERSION' | 'EXCLUDES'   | ['^1.0.0']       | ['2.0.0', 'x.y']               || true
      'BOOLEAN'          | 'NOT_EQUALS' | [true]           | [false, true]                  || false
      'BOOLEAN'          | 'NOT_EQUALS' | []               | [false]                        || false
      'DATE'             | 'EQUALS'     | ['2020-06-15']   | ['bogus']                      || false
      'DATE'             | 'NOT_EQUALS' | ['2020-06-15']   | ['bogus', '2020-06-16']        || true
      'IP_ADDRESS'       | 'NOT_EQUALS' | ['10.0.0.0/8']   | ['192.168.1.1', '10.1.2.3']    || false
      'IP_ADDRESS'       | 'EXCLUDES'   | ['10.0.0.0/8']   | ['::1', '192.168.1.1']         || true
  }

  @Unroll
  def "matcher vector: #type #conditional #values against #supplied is #result"() {
    expect:
      evaluate(type, conditional, values, [supplied]) == result
    where:
      type               | conditional      | values                                         | supplied                 || result
      'STRING'           | 'GREATER'        | ['a', 'b']                                     | 'A'                      || false
      'STRING'           | 'NOT_EQUALS'     | []                                             | 'a'                      || true
      'STRING'           | 'NOT_EQUALS'     | ['a', 'b']                                     | 'a'                      || false
      'STRING'           | 'REGEX'          | ['1']                                          | '10'                     || true
      'STRING'           | 'REGEX'          | ['^1$']                                        | '10'                     || false
      'STRING'           | 'EXCLUDES'       | []                                             | 'a'                      || true
      'NUMBER'           | 'EQUALS'         | [1, 2]                                         | '1.0'                    || true
      'NUMBER'           | 'GREATER'        | [10]                                           | '12abc'                  || false
      'NUMBER'           | 'EQUALS'         | [1000]                                         | '1e3'                    || false
      'NUMBER'           | 'EQUALS'         | ['1e3']                                        | 1000                     || false
      'NUMBER'           | 'STARTS_WITH'    | [1, 2]                                         | '100.0'                  || false
      'NUMBER'           | 'EXCLUDES'       | [1, 2]                                         | 0                        || false
      'NUMBER'           | 'EQUALS'         | ['2.50']                                       | 2.5d                     || true
      'NUMBER'           | 'EQUALS'         | [0.1d]                                         | '0.10000000000000001'    || true
      'NUMBER'           | 'NOT_EQUALS'     | [0.1d]                                         | '0.1'                    || false
      'NUMBER'           | 'EQUALS'         | [0.3d]                                         | 0.30000000000000004d     || false
      'NUMBER'           | 'NOT_EQUALS'     | [1, 2]                                         | 'abc'                    || false
      'SEMANTIC_VERSION' | 'EQUALS'         | ['1.2']                                        | '1.2'                    || true
      'SEMANTIC_VERSION' | 'EQUALS'         | ['2.0']                                        | '2.0.0'                  || true
      'SEMANTIC_VERSION' | 'EQUALS'         | ['1.2.3']                                      | '1.2.3-beta'             || false
      'SEMANTIC_VERSION' | 'GREATER'        | ['1.2']                                        | '1.2.3-beta'             || true
      'SEMANTIC_VERSION' | 'NOT_EQUALS'     | ['1.10.0', '1.2.0']                            | '1.10.0'                 || false
      'SEMANTIC_VERSION' | 'NOT_EQUALS'     | ['1.2.3']                                      | 'x.y'                    || false
      'SEMANTIC_VERSION' | 'INCLUDES'       | ['^1.2.0']                                     | '1.3.0'                  || true
      'SEMANTIC_VERSION' | 'INCLUDES'       | ['^1.2.0']                                     | '1.2.3-beta.1'           || false
      'SEMANTIC_VERSION' | 'INCLUDES'       | ['>=1.2.3-beta.2']                             | '1.2.3-beta.10'          || true
      'SEMANTIC_VERSION' | 'INCLUDES'       | ['1.2']                                        | '1.2.3'                  || true
      'SEMANTIC_VERSION' | 'EQUALS'         | ['1.2']                                        | '1.2.3'                  || false
      'SEMANTIC_VERSION' | 'EXCLUDES'       | ['1.x || >=3.0.0']                             | '2.0.0'                  || true
      'DATE'             | 'EQUALS'         | ['2020-06-15']                                 | '2020-06-15T23:30:00+10:00' || true
      'DATE'             | 'EQUALS'         | ['2020-06-15']                                 | '2020-06-15T10:00:00Z'   || true
      'DATETIME'         | 'EQUALS'         | ['2019-01-01T01:01:01Z']                       | '2019-01-01T01:01:01.123Z' || true
      'DATETIME'         | 'EQUALS'         | ['2021-05-05T10:00:00Z', '2022-01-01T00:00:00Z'] | '2021-05-05T10:00:00+02:00' || false
      'BOOLEAN'          | 'EQUALS'         | [false]                                        | 'x'                      || false
      'BOOLEAN'          | 'EQUALS'         | [true]                                         | 'TRUE'                   || true
      'BOOLEAN'          | 'GREATER'        | ['true']                                       | 'true'                   || false
      'IP_ADDRESS'       | 'INCLUDES'       | ['10.0.0.0/8']                                 | '0x0a.0.0.1'             || true
      'IP_ADDRESS'       | 'INCLUDES'       | ['10.0.0.0/8']                                 | '010.0.0.1'              || false
      'IP_ADDRESS'       | 'INCLUDES'       | ['10.0.0.0/24', '192.168.0.0/16']              | '192.168.0.0/24'         || true
  }

  @Unroll
  def "utc vector in Pacific/Auckland: #type #conditional #values against #supplied is #result"() {
    expect:
      evaluate(type, conditional, values, [supplied]) == result
    where:
      type       | conditional | values                    | supplied                  || result
      'DATETIME' | 'EQUALS'    | ['2021-05-05T10:00:00Z']  | '2021-05-05T10:00:00'     || true
      'DATETIME' | 'EQUALS'    | ['2021-05-05T10:00:00']   | '2021-05-05T10:00:00Z'    || true
      'DATETIME' | 'GREATER'   | ['2021-05-05T10:00:00Z']  | '2021-05-05T10:00:01.5'   || true
      'DATE'     | 'EQUALS'    | ['2020-06-15']            | '2020-06-15T23:30:00'     || true
      'DATETIME' | 'EQUALS'    | ['2021-05-05T10:00:00Z']  | '2021-05-05 10:00:00Z'    || false
      'DATE'     | 'EQUALS'    | ['2020-06-15']            | 1592179200000             || false
  }

  @Unroll
  def "a #type the context does not supply is now in UTC, whatever the machine's time zone"() {
    given: "a clock at 23:30 UTC, which is the next day in Auckland"
      def clock = Clock.fixed(Instant.parse('2020-06-15T23:30:00Z'), ZoneOffset.UTC)
    expect:
      evaluate(type, 'EQUALS', [value], null, clock)
    where:
      type       | value
      'DATE'     | '2020-06-15'
      'DATETIME' | '2020-06-15T23:30:00Z'
  }

  def "a supplied element that does not convert is not replaced by now"() {
    given:
      def clock = Clock.fixed(Instant.parse('2020-06-15T10:00:00Z'), ZoneOffset.UTC)
    expect:
      !evaluate('DATE', 'EQUALS', ['2020-06-15'], ['not-a-date'], clock)
  }

  @Unroll
  def "percentage attributes #attrs in #context give the key #key"() {
    given: "a strategy keyed on the percentage attributes, and a recording calculator"
      def keys = []
      def calc = { String k, String id -> keys << k; 0 } as io.featurehub.strategies.percentage.PercentageCalculator
      def strategy = new FeatureRolloutStrategy().id('s1').percentage(500000).percentageAttributes(attrs).value(true)
      def ctx = new TestContext(repo, null)
      context.each { k, v -> ctx.attrs(k, v) }
    when:
      new ApplyFeature(calc, new MatcherRegistry()).applyFeature([strategy], 'key', 'fv1', ctx)
    then:
      keys == [key]
    where:
      attrs                 | context                                     || key
      ['country', 'device'] | [country: ['nz'], device: ['mobile']]       || 'nz$mobile'
      ['country', 'device'] | [country: [''], device: ['mobile']]         || '<none>$mobile'
      ['country']           | [country: ['a', 'b']]                       || 'a,b'
      ['country']           | [:]                                         || '<none>'
  }

  def "the default percentage key is the session, else the user key, a list joined with commas"() {
    expect:
      new TestContext(repo, null).userKey('kwong').defaultPercentageKey() == 'kwong'
      new TestContext(repo, null).userKey('kwong').sessionKey('orm').defaultPercentageKey() == 'orm'
      new TestContext(repo, null).attrs('session', ['ling', 'orm']).defaultPercentageKey() == 'ling,orm'
      new TestContext(repo, null).userKey('').defaultPercentageKey() == null
      new TestContext(repo, null).defaultPercentageKey() == null
  }
}
