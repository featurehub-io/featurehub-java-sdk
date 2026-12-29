package io.featurehub.client.jersey

import org.apache.logging.log4j.Level
import org.apache.logging.log4j.LogManager
import org.apache.logging.log4j.core.LogEvent
import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.AbstractAppender
import org.apache.logging.log4j.core.config.LoggerConfig
import org.apache.logging.log4j.core.config.Property
import org.slf4j.LoggerFactory

import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord

/**
 * Records everything io.featurehub logs, at every level, trace included: each message and the text of every error
 * logged with it (and their causes), so a test can check none of it has a secret. What the SDK's libraries write
 * themselves counts too (featurehub-protocol.yaml featurehub_edge.request_url.in_logs, 1.27.0): everything logged
 * through java.util.logging at every level, and standard output and error. The test's own server is left out.
 */
class LogRecorder {
  static class Recording extends AbstractAppender {
    final List<String> lines = new CopyOnWriteArrayList<>()

    Recording() {
      super('log-recorder-' + UUID.randomUUID(), null, null, true, Property.EMPTY_ARRAY)
    }

    @Override
    void append(LogEvent event) {
      def text = new StringBuilder(event.message.formattedMessage)
      def thrown = event.thrown
      def seen = 0

      while (thrown != null && seen++ < 10) {
        text.append('\n').append(thrown.toString())
        thrown.suppressed.each { text.append('\n').append(it.toString()) }
        thrown = thrown.cause
      }

      lines.add(text.toString())
    }
  }

  private final Recording recording = new Recording()
  private final List<String> written = new CopyOnWriteArrayList<>()
  private java.util.logging.Level julPrevious
  private PrintStream out
  private PrintStream err

  // the test's own server (MockWebServer, say) logs the requests it gets, which is not the SDK's. And the JDK's
  // HttpURLConnection, which Jersey's default connector uses, logs each request's URL at FINEST
  // ("ProxySelector Request for ..."): the SDK cannot turn that off without changing the application's own logging,
  // so it is a known difference (README, Manual assembly) and left out here
  static boolean testServer(String name) {
    name != null && (name.toLowerCase().contains('mockwebserver') || name.startsWith('sun.net.www.protocol.http.'))
  }

  private final Handler jul = new Handler() {
    @Override
    void publish(LogRecord r) {
      if (testServer(r.loggerName)) return
      def text = new StringBuilder(String.valueOf(r.message))
      if (r.parameters) text.append(' ').append(r.parameters.collect { String.valueOf(it) }.join(' '))
      def thrown = r.thrown
      def seen = 0
      while (thrown != null && seen++ < 10) {
        text.append('\n').append(thrown.toString())
        thrown = thrown.cause
      }
      written.add(text.toString())
    }

    @Override void flush() {}
    @Override void close() {}
  }

  // a stream that writes to the original one too, and records each line
  private PrintStream tee(PrintStream original) {
    def recorder = this
    return new PrintStream(new OutputStream() {
      final ByteArrayOutputStream line = new ByteArrayOutputStream()

      @Override
      synchronized void write(int b) {
        original.write(b)
        if (b == ('\n' as char)) {
          recorder.written.add(line.toString('UTF-8'))
          line.reset()
        } else {
          line.write(b)
        }
      }
    }, true, 'UTF-8')
  }
  private LoggerConfig loggerConfig
  private Level previous
  private LoggerContext context

  LogRecorder start() {
    context = (LoggerContext) LogManager.getContext(false)
    loggerConfig = context.configuration.getLoggerConfig('io.featurehub')
    previous = loggerConfig.level
    recording.start()
    loggerConfig.addAppender(recording, Level.ALL, null)
    loggerConfig.level = Level.ALL
    context.updateLoggers()

    def root = java.util.logging.Logger.getLogger('')
    julPrevious = root.level
    jul.level = java.util.logging.Level.ALL
    root.addHandler(jul)
    root.level = java.util.logging.Level.ALL
    out = System.out
    err = System.err
    System.out = tee(out)
    System.err = tee(err)
    return this
  }

  /**
   * @return every line logged so far, waiting for the asynchronous loggers to deliver them
   */
  List<String> lines() {
    def sentinel = 'log-recorder-sentinel-' + UUID.randomUUID()
    LoggerFactory.getLogger('io.featurehub.logrecorder').error(sentinel)
    def deadline = System.currentTimeMillis() + 10000

    while (!recording.lines.any { it == sentinel } && System.currentTimeMillis() < deadline) {
      Thread.sleep(10)
    }

    System.out.flush()
    System.err.flush()
    return recording.lines.findAll { !it.startsWith('log-recorder-sentinel-') } + written
  }

  /**
   * @return the lines that have any of the secrets
   */
  List<String> leaks(Collection<String> secrets) {
    return lines().findAll { line -> secrets.any { line.contains(it) } }
  }

  void stop() {
    System.out = out
    System.err = err
    def root = java.util.logging.Logger.getLogger('')
    root.removeHandler(jul)
    root.level = julPrevious
    loggerConfig.removeAppender(recording.name)
    loggerConfig.level = previous
    context.updateLoggers()
    recording.stop()
  }
}
