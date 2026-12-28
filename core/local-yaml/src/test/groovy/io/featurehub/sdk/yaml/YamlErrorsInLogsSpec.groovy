package io.featurehub.sdk.yaml

import org.slf4j.Logger
import spock.lang.Specification

import java.nio.file.Files

/**
 * featurehub-protocol.yaml featurehub_edge.request_url.in_logs, conformance errors-in-logs: of a YAML features file
 * that cannot be read only the kind of error and the line number are logged, as a parser's message can quote the file.
 */
class YamlErrorsInLogsSpec extends Specification {
  def "errors-in-logs: a file with an undefined alias logs the kind of error and its line, never the alias"() {
    given:
      def file = Files.createTempFile('omu-co', '.yaml').toFile()
      file.deleteOnExit()
      file.text = "flagValues:\n  kwong-pastry: true\n  juad: *always-wonder\n"
      List<String> logged = []
      def log = Mock(Logger)
      log._(*_) >> { args -> logged << args.flatten().collect { String.valueOf(it) }.join(' ') }
    when:
      def values = YamlLoader.readFlagValues(file, log)
    then:
      values.isEmpty()
      !logged.isEmpty()
      logged.every { !it.contains('always-wonder') }
      logged.any { it.contains('line 3') }
  }

  def "errors-in-logs: #what is read without always-wonder in the logs, with the line where the parser gives one"() {
    given:
      def file = Files.createTempFile('omu-co', '.yaml').toFile()
      file.deleteOnExit()
      file.text = text
      List<String> logged = []
      def log = Mock(Logger)
      log._(*_) >> { args -> logged << args.flatten().collect { String.valueOf(it) }.join(' ') }
    when:
      def values = YamlLoader.readFlagValues(file, log)
    then: "SnakeYAML accepts a key given twice, the last one winning: the spec allows either"
      what == 'the same key twice' || (values.isEmpty() && !logged.isEmpty())
      logged.every { !it.contains('always-wonder') }
      line == null || logged.any { it.contains("line ${line}") }
    where:
      what                     | text                                                   || line
      'an undefined alias'     | 'flagValues:\n  chago: *always-wonder\n'               || 2
      'the same key twice'     | 'flagValues:\n  always-wonder: 1\n  always-wonder: 2\n' || null
      'an unclosed quote'      | 'flagValues:\n  chago: "always-wonder\n'               || null
      'an unknown tag'         | 'flagValues:\n  chago: !always-wonder 1\n'             || 2
      'nothing but text'       | 'always-wonder\n'                                      || null
      'the text as flagValues' | 'flagValues: always-wonder\n'                          || null
  }
}
