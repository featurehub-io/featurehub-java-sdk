package todo.e2e

import io.featurehub.client.FeatureUpdateResult
import io.featurehub.sse.model.FeatureStateUpdate
import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Tag

/**
 * todo-server-tests.yaml scenarios tagged featurehub-only: the feature updater and locking, through FeatureHub only.
 */
// they need a FeatureHub (and a todo server): without one, as in a normal build, they are skipped
@Requires({ System.getenv('FEATUREHUB_EDGE_URL') })
@Tag('featurehub-only')
class FeatureHubOnlySpec extends Specification {
  @Shared Harness harness

  def setupSpec() {
    harness = Harness.get()
  }

  def "#id: a locked feature's value can't be changed without unlocking it"() {
    given:
      harness.set(feature, value)
      harness.lock(feature, value)
    when: "its value is updated without unlocking"
      def result = harness.update(feature, new FeatureStateUpdate().value(changed))
    then: "SHOULD be notPossible (412)"
      !result.success
      result.outcome == FeatureUpdateResult.Outcome.NOT_POSSIBLE
    and: "it stays locked, with its value"
      harness.await(feature, value, true)
    where:
      id             | feature                      | value       || changed
      'boolean-lock' | 'FEATURE_TITLE_TO_UPPERCASE' | true        || false
      'number-lock'  | 'FEATURE_NUMBER'             | 26          || 35
      'string-lock'  | 'FEATURE_STRING'             | 'ugg-boots' || 'run'
  }

  def "#id: a value that isn't of the feature's type is refused"() {
    when:
      def result = harness.update(feature, new FeatureStateUpdate().lock(false).value('foo'))
    then: "SHOULD be invalid (400)"
      !result.success
      result.outcome == FeatureUpdateResult.Outcome.INVALID
    where:
      id                       | feature
      'boolean-rejects-string' | 'FEATURE_TITLE_TO_UPPERCASE'
      'number-rejects-string'  | 'FEATURE_NUMBER'
      'json-rejects-non-json'  | 'FEATURE_JSON'
  }

  def cleanupSpec() {
    // the boolean feature is left off and unlocked, as the todo-api scenarios expect
    harness?.set('FEATURE_TITLE_TO_UPPERCASE', false)
  }
}
