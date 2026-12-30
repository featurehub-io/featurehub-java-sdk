package io.featurehub.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import io.featurehub.sse.model.FeatureRolloutStrategy
import io.featurehub.strategies.matchers.JsValues
import io.featurehub.strategies.matchers.MatcherRegistry
import io.featurehub.strategies.percentage.PercentageMumurCalculator
import spock.lang.Shared
import spock.lang.Specification

import java.util.concurrent.ExecutorService

/**
 * The strategy scenarios (the "apply" section) of the rollout-strategies spec's golden fixture
 * (featurehub-sdk-docs specs/fixtures/typescript_golden.json, copied to src/test/resources and kept identical):
 * the whole algorithm, percentages and attributes together, as rollout-strategies.yaml golden_fixture.sections.apply
 * says. Only matched / value / strategyId are checked, never the `typescript` record.
 */
class GoldenApplySpec extends Specification {
  @Shared ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
  @Shared Map fixture = mapper.readValue(GoldenApplySpec.getResourceAsStream('/typescript_golden.json'), Map)
  @Shared List<Map> scenarios = fixture.apply as List<Map>

  ClientFeatureRepository repo
  ApplyFeature applyFeature = new ApplyFeature(new PercentageMumurCalculator(), new MatcherRegistry())

  def setup() {
    def exec = [
      execute: { Runnable cmd -> cmd.run() },
      shutdownNow: { -> },
      isShutdown: { false }
    ] as ExecutorService

    repo = new ClientFeatureRepository(exec)
  }

  /**
   * known_typescript_bugs: "empty strategy first" records TypeScript's NaN share, which implementations must not
   * reproduce, so the reference runner skips it.
   *
   * A Java context holds every attribute as strings, so it cannot supply the number 0, which JavaScript reads as falsy
   * for a percentage attribute ("<none>"); "0" the string is truthy in JavaScript too, so the scenario that supplies
   * the number is the one case a Java context cannot express.
   */
  boolean skipped(Map scenario) {
    if (scenario.name == 'empty strategy first') {
      return true
    }

    return scenario.context.values().any { it instanceof Number && it == 0 }
  }

  def "the fixture has every strategy scenario"() {
    expect:
      scenarios.size() == 465
  }

  def "every strategy scenario gives the fixture's matched, value and strategyId"() {
    given:
      def failures = []
      def ran = 0
    when:
      scenarios.findAll { !skipped(it) }.each { s ->
        ran++
        List<FeatureRolloutStrategy> strategies = (s.strategies as List).collect {
          mapper.convertValue(it, FeatureRolloutStrategy)
        }

        def ctx = new TestContext(repo, null)
        (s.context as Map).each { String k, v ->
          ctx.attrs(k, v instanceof List ? (v as List).collect { JsValues.toString(it) } : [JsValues.toString(v)])
        }

        def applied
        try {
          applied = applyFeature.applyFeature(strategies, 'f', s.featureValueId as String, ctx)
        } catch (Exception e) {
          failures << "${s.name} ${s.context}: threw ${e}"
          return
        }

        if (applied.matched != s.matched || applied.strategyId != s.strategyId || applied.value != s.value) {
          failures << "${s.name} ${s.context}: expected ${s.matched}/${s.strategyId}/${s.value}, got ${applied.matched}/${applied.strategyId}/${applied.value}"
        }
      }
    then:
      ran > 450
      failures.isEmpty() || { println("${failures.size()} failures\n  " + failures.take(40).join('\n  ')); false }()
  }

  def "the empty strategy first is skipped and the 100% strategy matches anyone with a percentage key"() {
    given: "a strategy with neither a percentage nor attributes, then a 100% one"
      def strategies = [
        new FeatureRolloutStrategy().id('empty').value('nothing'),
        new FeatureRolloutStrategy().id('all').percentage(1000000).value('everyone')
      ]
    and: "a context with a user key"
      def ctx = new TestContext(repo, null).userKey('ling')
    when:
      def applied = applyFeature.applyFeature(strategies, 'f', 'fv1', ctx)
    then:
      applied.matched
      applied.strategyId == 'all'
      applied.value == 'everyone'
  }
}
