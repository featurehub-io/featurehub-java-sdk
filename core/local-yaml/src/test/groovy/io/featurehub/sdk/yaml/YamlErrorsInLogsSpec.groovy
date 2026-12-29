package io.featurehub.sdk.yaml

import org.slf4j.Logger
import spock.lang.Specification

import java.nio.file.Files
import java.util.logging.Handler
import java.util.logging.LogRecord

/**
 * featurehub-protocol.yaml featurehub_edge.request_url.in_logs, conformance errors-in-logs: of a YAML features file
 * that cannot be read only the kind of error and the line number are logged, as a parser's message can quote the file.
 * What the parser writes itself, to standard output or error or to java.util.logging, counts too (protocol 1.27.0).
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
      def written = written { YamlLoader.readFlagValues(file, log) }
      def values = written.result
    then: "a key given twice is refused, and SnakeYAML ignores an unknown directive: the spec allows either"
      what in accepted || (values.isEmpty() && !logged.isEmpty())
      logged.every { !it.contains('always-wonder') }
      !written.out.contains('always-wonder')
      !written.err.contains('always-wonder')
      written.jul.every { !it.contains('always-wonder') }
      line == null || logged.any { it.contains("line ${line}") }
    where:
      what                     | text                                                   || line
      'an undefined alias'     | 'flagValues:\n  chago: *always-wonder\n'               || 2
      'the same key twice'     | 'flagValues:\n  always-wonder: 1\n  always-wonder: 2\n' || 3
      'an unclosed quote'      | 'flagValues:\n  chago: "always-wonder\n'               || null
      'an unknown tag'         | 'flagValues:\n  chago: !always-wonder 1\n'             || 2
      'nothing but text'       | 'always-wonder\n'                                      || null
      'the text as flagValues' | 'flagValues: always-wonder\n'                          || null
      'an unknown directive'   | '%always-wonder 1\n---\nflagValues:\n  chago: true\n'  || null
  }

  static final List<String> accepted = ['an unknown directive']

  // what the block writes to standard output and error, and to java.util.logging, whatever the logger
  static Map written(Closure block) {
    def out = new ByteArrayOutputStream()
    def err = new ByteArrayOutputStream()
    List<String> jul = []
    def handler = new Handler() {
      void publish(LogRecord r) { jul << "${r.message} ${r.parameters} ${r.thrown}".toString() }
      void flush() {}
      void close() {}
    }
    def root = java.util.logging.Logger.getLogger('')
    def oldOut = System.out
    def oldErr = System.err
    root.addHandler(handler)
    System.out = new PrintStream(out, true, 'UTF-8')
    System.err = new PrintStream(err, true, 'UTF-8')
    try {
      def result = block()
      return [result: result, out: out.toString('UTF-8'), err: err.toString('UTF-8'), jul: jul]
    } finally {
      System.out = oldOut
      System.err = oldErr
      root.removeHandler(handler)
    }
  }
}
