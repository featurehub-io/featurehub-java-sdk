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

/**
 * Records everything io.featurehub logs, at every level, trace included: each message and the text of every error
 * logged with it (and their causes), so a test can check none of it has a secret.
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

    return recording.lines.findAll { !it.startsWith('log-recorder-sentinel-') }
  }

  /**
   * @return the lines that have any of the secrets
   */
  List<String> leaks(Collection<String> secrets) {
    return lines().findAll { line -> secrets.any { line.contains(it) } }
  }

  void stop() {
    loggerConfig.removeAppender(recording.name)
    loggerConfig.level = previous
    context.updateLoggers()
    recording.stop()
  }
}
