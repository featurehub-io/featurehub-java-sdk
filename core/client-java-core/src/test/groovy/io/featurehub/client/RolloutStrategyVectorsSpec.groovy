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

  // --- rollout-strategies.yaml 2.1.0 ---

  @Unroll
  def "2.1.5 SEMANTIC_VERSION.range: INCLUDES #range for #supplied is #result"() {
    expect:
      evaluate('SEMANTIC_VERSION', 'INCLUDES', [range], [supplied]) == result
    where:
      range                    | supplied     || result
      // build metadata is ignored, after a partial version too
      '^1.2+build'             | '1.3.0'      || true
      '^1.2+build'             | '2.0.0'      || false
      // with an alternative that is any version, the range is *, which has no pre-releases
      '* || >=1.2.3-beta'      | '1.2.3-beta' || false
      '>=0.0.0 || >=1.2.3-beta' | '1.2.3-beta' || false
      // neither alternative is any version
      '>=1.2.3-beta || ^3.0.0' | '1.2.3-beta' || true
  }

  @Unroll
  def "invalid_date_vectors: #d is not a date-time, so it is dropped and NOT_EQUALS does not match either"() {
    expect:
      !evaluate('DATETIME', 'EQUALS', [d], [d])
      !evaluate('DATETIME', 'NOT_EQUALS', ['2000-01-01T00:00:00Z'], [d])
    where:
      d << ["2020-13-45", "2020-00-10", "2020-02-30", "2021-02-29", "2020-04-31", "2020-02-30T10:00:00Z",
            "2021-05-05T24:00:00Z", "2021-05-05T10:60:00Z", "2021-05-05T23:59:60Z", "2021-05-05T10:00:00+24:00",
            "2021-05-05T10:00:00+05:75", "2021-05-05T10:00:00+99:99"]
  }

  @Unroll
  def "invalid_date_vectors: #d is a date-time"() {
    expect:
      evaluate('DATETIME', 'EQUALS', [d], [d])
    where:
      d << ["2020-02-29", "2021-05-05T23:59:59Z", "2021-05-05T10:00:00+23:59"]
  }

  def "an offset of 23:59 is applied: the same instant in UTC"() {
    expect:
      evaluate('DATETIME', 'EQUALS', ['2021-05-04T10:01:00Z'], ['2021-05-05T10:00:00+23:59'])
      evaluate('DATETIME', 'EQUALS', ['2021-05-06T09:59:00Z'], ['2021-05-05T10:00:00-23:59'])
  }

  @Unroll
  def "mixed_regex_vectors: #values against #supplied is #result, in either order"() {
    expect:
      evaluate('STRING', 'REGEX', values, [supplied]) == result
      evaluate('STRING', 'REGEX', values.reverse(), [supplied]) == result
    where:
      values             | supplied || result
      // rollout-strategies.yaml 2.1.1 matchers.mixed_regex_vectors
      ['a++', '^orm$']   | 'orm'    || true
      ['(', '^orm$']     | 'orm'    || true
      ['[z-a]', '^orm$'] | 'ling'   || false
  }

  @Unroll
  def "mixed_ip_vectors: #conditional #values against #supplied is #result, in either order"() {
    expect:
      evaluate('IP_ADDRESS', conditional, values, [supplied]) == result
      evaluate('IP_ADDRESS', conditional, values.reverse(), [supplied]) == result
    where:
      conditional  | values                             | supplied   || result
      // rollout-strategies.yaml 2.1.1 matchers.mixed_ip_vectors
      'EQUALS'     | ['2001:db8::/32', '10.0.0.0/8']    | '10.1.1.1' || true
      'INCLUDES'   | ['10.0.0.0/33', '10.0.0.0/8']      | '10.1.1.1' || true
      'EQUALS'     | ['2001:db8::/32', '10.0.0.0/8']    | '8.8.8.8'  || false
      'NOT_EQUALS' | ['2001:db8::/32', '10.0.0.0/8']    | '8.8.8.8'  || false
      'EXCLUDES'   | ['10.0.0.0/33', '10.0.0.0/8']      | '8.8.8.8'  || false
      // and with the supplied address inside the valid block
      'NOT_EQUALS' | ['2001:db8::/32', '10.0.0.0/8']    | '10.1.1.1' || false
      'EXCLUDES'   | ['10.0.0.0/33', '10.0.0.0/8']      | '10.1.1.1' || false
  }

  @Unroll
  def "regex_vectors: #pattern against #supplied is #result, as in JavaScript"() {
    expect:
      evaluate('STRING', 'REGEX', [pattern], [supplied]) == result
    where:
      pattern          | supplied          || result
      // rollout-strategies.yaml matchers.regex_vectors
      '^[\\w-\\.]+$'   | 'kwong-pastry.co' || true
      '^[\\w-.]+$'     | 'kwong-pastry.co' || true
      '^a\\_b$'        | 'a_b'             || true
      '^a[^]b$'        | 'a\nb'           || true
      '^\\s$'          | '\u00a0'         || true
      '^\\s$'          | '\ufeff'         || true
      '^\\s$'          | '\u0085'         || false
      '^a++$'          | 'aa'              || false
      '^a{2}+$'        | 'aa'              || false
      '(?i)ling'       | 'LING'            || false
      '[]'             | 'a'               || false
      '^[^\\S\\n]$'    | ' '               || true
      '^[^\\S\\n]$'    | '\n'             || false
      '^\\Z$'          | 'Z'               || true
      '^\\a$'          | 'a'               || true
      '^\\h$'          | 'h'               || true
      '^[\\d-a-c]$'    | '-'               || true
      '^[\\d-a-c]$'    | 'b'               || false
      '^.$'            | '\r'             || false
      '^.$'            | '\u2028'         || false
      '^\\w$'          | '\u00e9'         || false
      '\u00e9\\b'     | '\u00e9'         || false
      '^[a&&b]$'       | '&'               || true
      '^a{,2}$'        | 'a{,2}'           || true
      // more places Java reads a JavaScript pattern differently
      '^[\\s]$'        | '\u3000'         || true
      '^\\S$'          | '\u00a0'         || false
      '^\\S$'          | '\u0085'         || true
      '^.$'            | '\u0085'         || true
      '^ling$'         | 'ling\n'         || false
      '^a[]b$'         | 'ab'              || false
      '^[\\d-a-c]$'    | 'c'               || true
      '^[\\d-a-c]$'    | '7'               || true
      '^\\Qa$'         | 'Qa'              || true
      '^\\p{L}$'       | 'p{L}'            || true
      '^(?>a)$'        | 'a'               || false
      '^a{2,1}$'       | 'aa'              || false
      '^[z-a]$'        | 'm'               || false
      '(ling'          | '(ling'           || false
      '^\\x41\\u0042$' | 'AB'              || true
      '^\\cJ$'         | '\n'             || true
      '^\\v$'          | '\u000b'         || true
      '^(orm)\\1$'     | 'ormorm'          || true
      '^(?<who>ling)\\k<who>$' | 'lingling' || true
      '^[\\b]$'        | '\b'             || true
      '\\bkwong\\b'    | 'abu kwong'       || true
      '^a+?$'          | 'aaa'             || true
      '^(?:or)+m$'     | 'ororm'           || true
      '^(?=l)ling$'    | 'ling'            || true
      '^\\$\\.$'       | '$.'              || true
      '^}$'            | '}'               || true
      '^]$'            | ']'               || true
      // rollout-strategies.yaml 2.1.2: without flags \p, \P and \k are plain letters
      '^\\p{L}$'       | 'o'               || false
      '^\\pL$'         | 'pL'              || true
      '^\\p{2}$'       | 'pp'              || true
      '^[\\p{L}]$'     | 'L'               || true
      '^[\\p{L}]$'     | 'o'               || false
      '^\\P{L}$'       | 'P{L}'            || true
      '^\\P{L}$'       | '1'               || false
      '^\\k$'          | 'k'               || true
      '^\\k<a>$'       | 'k<a>'            || true
      'a(?<=a)?'       | 'a'               || false
      'a(?=b)?'        | 'a'               || true
      // rollout-strategies.yaml 2.1.3: \\k<name> with a named group, and \\x and \\u without their hex digits
      '^(?<a>x)\\k<a>$' | 'xx'            || true
      '^\\x$'          | 'x'               || true
      '^\\x4$'         | 'x4'              || true
      '^\\x41$'        | 'A'               || true
      '^\\u$'          | 'u'               || true
      '^\\u12$'        | 'u12'             || true
      '^\\u0041$'      | 'A'               || true
      // rollout-strategies.yaml 2.1.4: \\u{2} is u repeated, in a class it is its letters, and after \\\\ u is a letter
      '^\\u{2}$'       | 'uu'              || true
      '^[\\u{2}]$'     | '2'               || true
      '^\\\\u{2}$'     | '\\uu'           || true
      // matchers.regex allows these three to differ where the SDK documents it, as README.adoc does: Java reads an
      // emoji as one character, where JavaScript reads its two UTF-16 units
      '^.$'            | '\uD83C\uDF4D'   || true
      '^..$'           | '\uD83C\uDF4D'   || false
      '^[\uD83C\uDF4D]$' | '\uD83C\uDF4D' || true
  }

  @Unroll
  def "unicode_vectors: #conditional #values against #supplied is #result, comparing code units"() {
    expect:
      evaluate('STRING', conditional, values, [supplied]) == result
    where:
      conditional   | values        | supplied        || result
      // rollout-strategies.yaml 2.1.2 matchers.unicode_vectors: a composed \u00e9 and e followed by \u0301 differ
      'EQUALS'      | ['\u00e9']    | 'e\u0301'       || false
      'NOT_EQUALS'  | ['\u00e9']    | 'e\u0301'       || true
      'ENDS_WITH'   | ['\u00e9']    | 'cafe\u0301'    || false
      'STARTS_WITH' | ['e']         | 'e\u0301'       || true
      'INCLUDES'    | ['\u0301']    | 'e\u0301'       || true
  }


  def "matchers.unknown: an attribute type FeatureHub adds later, read from JSON, never matches nor fails, and the other strategies still apply"() {
    given:
      def json = '''[{"id": "00000000-0000-4000-8000-00000000000a", "key": "keep-silent", "version": 1, "type": "BOOLEAN",
        "value": false, "l": false, "strategies": [
          {"id": "s1", "value": true, "attributes": [{"fieldName": "f", "type": "FUTURE_TYPE", "conditional": "EQUALS", "values": ["ling"]}]},
          {"id": "s2", "value": true, "attributes": [{"fieldName": "userkey", "type": "STRING", "conditional": "EQUALS", "values": ["orm"]}]}
        ]}]'''
      def features = new io.featurehub.javascript.Jackson2ObjectMapper().readFeatureStates(json)
      repo.updateFeatures(features, 'streaming')
    when:
      def ling = new TestContext(repo, null)
      ling.attrs('f', ['ling'])
      ling.userKey('ling')
      def orm = new TestContext(repo, null)
      orm.userKey('orm')
    then:
      features.size() == 1
      ling.feature('keep-silent').flag == false
      orm.feature('keep-silent').flag == true
  }
}
