package todo.e2e

import spock.lang.Requires
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Tag



/**
 * todo-server-tests.yaml scenarios tagged todo-api: change a feature, wait for this SDK's client to see it, then
 * check the todo server shows it.
 */
// they need a FeatureHub (and a todo server): without one, as in a normal build, they are skipped
@Requires({ System.getenv('FEATUREHUB_EDGE_URL') })
@Tag('todo-api')
class TodoApiSpec extends Specification {
  @Shared Harness harness

  def setupSpec() {
    harness = Harness.get()
  }

  String user() {
    // harness.per_scenario: a fresh list
    def user = "lingorm-${UUID.randomUUID()}"
    harness.deleteTodos(user)
    user
  }

  def "boolean-on: with FEATURE_TITLE_TO_UPPERCASE on, a title is upper case"() {
    given:
      def user = user()
      harness.set('FEATURE_TITLE_TO_UPPERCASE', true)
    when:
      harness.addTodo(user, 'Buy eggs')
    then:
      harness.listContains(user, 'BUY EGGS')
    cleanup: "harness.after"
      harness.set('FEATURE_TITLE_TO_UPPERCASE', false)
  }

  def "#id: #feature set to #value turns '#title' into '#expected'"() {
    given: "harness.background"
      harness.set('FEATURE_TITLE_TO_UPPERCASE', false)
      def user = user()
      harness.set(feature, value)
    when:
      harness.addTodo(user, title)
    then:
      harness.listContains(user, expected)
    where:
      id                      | feature                      | value                || title      | expected
      'boolean-off'           | 'FEATURE_TITLE_TO_UPPERCASE' | false                || 'Buy eggs' | 'Buy eggs'
      'string-milk'           | 'FEATURE_STRING'             | 'milk'               || 'buy'      | 'buy milk'
      'string-bread'          | 'FEATURE_STRING'             | 'bread'              || 'buy'      | 'buy bread'
      'string-multiple-words' | 'FEATURE_STRING'             | 'foo bar baz'        || 'buy'      | 'buy foo bar baz'
      'string-empty'          | 'FEATURE_STRING'             | ''                   || 'buy'      | 'buy '
      'string-not-set'        | 'FEATURE_STRING'             | NotSet.NOT_SET            || 'buy'      | 'buy'
      'number-one'            | 'FEATURE_NUMBER'             | 1                    || 'pay'      | 'pay 1'
      'number-decimal'        | 'FEATURE_NUMBER'             | 507598.258978        || 'pay'      | 'pay 507598.258978'
      'number-zero'           | 'FEATURE_NUMBER'             | 0                    || 'pay'      | 'pay 0'
      'number-negative'       | 'FEATURE_NUMBER'             | -16746.43            || 'pay'      | 'pay -16746.43'
      'number-not-set'        | 'FEATURE_NUMBER'             | NotSet.NOT_SET            || 'pay'      | 'pay'
      'json-bar'              | 'FEATURE_JSON'               | '{"foo":"bar"}'      || 'find'     | 'find bar'
      'json-baz'              | 'FEATURE_JSON'               | '{"foo":"baz"}'      || 'find'     | 'find baz'
      'json-not-set'          | 'FEATURE_JSON'               | NotSet.NOT_SET            || 'find'     | 'find'
  }
}
