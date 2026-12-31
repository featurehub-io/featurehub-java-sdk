package io.featurehub.okhttp

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.FeatureHubEnvironment
import io.featurehub.sse.model.FeatureStateUpdate
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import spock.lang.Specification
import spock.lang.Unroll

import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * featurehub-protocol.yaml featurehub_edge.request_url.in_logs, conformance urls-in-logs, over HTTP: with every log
 * level recorded, a host with a user, password and query of its own, an API key and a user's context. Streaming,
 * polling, a snapshot request and an update, each succeeding, rejected, failing to connect and given a URL okhttp
 * refuses, and FeatureHub answering with the URL in its body. Neither the logs nor any error has any of them.
 */
class UrlsInLogsSpec extends Specification {
  static final String PASSWORD = 'chago-secret'
  static final String TOKEN = 'tofu-token'
  static final String KEY_SECRET = 'kornaphat-secret-key'
  static final String API_KEY = "a1b2c3d4-0000-4000-8000-000000000001/${KEY_SECRET}"
  static final String CONTEXT_VALUE = 'lingling-secret'
  static final List<String> SECRETS = [PASSWORD, TOKEN, KEY_SECRET, CONTEXT_VALUE]

  // mistyped hosts, most of which the HTTP client refuses (conformance urls-in-logs and stack-traces, protocol 1.28.2): a space in the host,
  // no http:// or https://, with and without a user and password, and a password with no host name, read as the port
  static final Map<String, String> REFUSED = [
    'a space in the host'                 : "http://kwong:${PASSWORD}@isaan host:1".toString(),
    'no http:// or https://'              : 'kwong.example.com',
    'a password and no http:// or https://': "kwong:${PASSWORD}@kwong.example.com".toString(),
    'a password and no host name'         : "http://kwong:${PASSWORD}/isaan".toString(),
    // protocol 1.28.3: more mistyped hosts. A password with a slash in it ends up in the path
    'a password and a path, nothing else' : "kwong:${PASSWORD}/isaan".toString(),
    'a user and password, nothing else'   : "kwong:${PASSWORD}".toString(),
    'a password with a slash in it'       : "http://kwong:1/${PASSWORD}@kwong.example.com".toString(),
    'one slash after http:'               : "http:/kwong:${PASSWORD}@kwong.example.com".toString(),
    'no slashes after http:'              : "http:kwong:${PASSWORD}@kwong.example.com".toString(),
    // protocol 1.28.4: the @ after a ? or #, and a password read as the host name
    'a password with a slash and a ?'     : "http://kwong:1/${PASSWORD}?word@kwong.example.com".toString(),
    'a password with a slash and a #'     : "http://kwong:1/${PASSWORD}#word@kwong.example.com".toString(),
    'a password as the host name'         : "kwong://${PASSWORD}/isaan".toString(),
    'no scheme, and a password as the host': "//${PASSWORD}/isaan".toString(),
    // protocol 1.28.5: a host name with a % in it
    'a password and %40 in the host name' : "http://${PASSWORD}%40kwong.example.com/".toString(),
    // protocol 1.28.6 host_name_escapes: refused when the config is made, with or without http://
    'a password and %2F in the host name' : "http://${PASSWORD}%2Fx/".toString(),
    'a password and %C3%A9 in the host name': "http://${PASSWORD}%C3%A9/".toString(),
    '%40 in the host name, no http://'    : "${PASSWORD}%40kwong.example.com/".toString(),
    // protocol 1.28.8: %25, and a host name found around a control character and a backslash
    'a password and %25 in the host name' : "http://${PASSWORD}%25x/".toString(),
    'a control character before the URL'  : "\u0001http://${PASSWORD}%C3%A9/".toString(),
    'a backslash for a slash'             : "http:/\\${PASSWORD}%C3%A9/".toString(),
    // protocol 1.28.9: three slashes, and a user before the host name
    'three slashes and %61'               : "http:///${PASSWORD}%61x/".toString(),
    'three slashes, a user and %C3%A9'    : "https:///ling@${PASSWORD}%C3%A9".toString(),
    'a backslash then a slash, and %61'   : "http:\\/${PASSWORD}%61x/".toString(),
    // protocol 1.28.10: no slash, one slash, and a backslash after the first two
    'no slash and %61'                    : "http:${PASSWORD}%61x/".toString(),
    'one slash and %61'                   : "http:/${PASSWORD}%61x/".toString(),
    'a backslash after two slashes'       : "http://\\/${PASSWORD}%61x/".toString(),
  ]

  MockWebServer server = new MockWebServer()
  LogRecorder recorder
  EdgeFeatureHubConfig config
  volatile String answer
  volatile String mode

  String leak() {
    return "http://kwong:${PASSWORD}@127.0.0.1:${server.port}/features/${API_KEY}?token=${TOKEN}&userkey=${CONTEXT_VALUE}"
  }

  String featureWithUrlKey() {
    return "{\"id\": \"00000000-0000-4000-8000-00000000000a\", \"key\": \"${leak()}\", \"version\": 1, \"type\": \"BOOLEAN\", \"value\": true}"
  }

  def setup() {
    recorder = new LogRecorder().start()
    server.dispatcher = new Dispatcher() {
      @Override
      MockResponse dispatch(RecordedRequest request) {
        def streaming = mode == 'streaming'
        def feature = '{"id": "00000000-0000-4000-8000-00000000000b", "key": "uni", "version": 1, "type": "BOOLEAN", "value": true}'

        switch (answer) {
          case 'features':
            if (request.method == 'PUT') return new MockResponse().setResponseCode(200)
            if (streaming) return stream("event: features\ndata: [${feature}]\n\n")
            if (mode == 'snapshot') return json("{\"sha\": \"s1\", \"features\": [${feature}]}")
            return json("[{\"id\": \"a1b2c3d4-0000-4000-8000-000000000001\", \"features\": [${feature}]}]")
          case 'rejected':
            return new MockResponse().setResponseCode(401).setBody("not allowed: ${leak()}")
          case 'a page with the URL':
            return new MockResponse().setResponseCode(200).setHeader('Content-Type', 'text/html')
              .setBody("<html>Not found: ${leak()}</html>")
          case 'a 503 whose status text and Content-Type are the URL':
            return new MockResponse().setStatus("HTTP/1.1 503 ${leak()}").setHeader('Content-Type', "text/html; url=${leak()}")
          case 'a 200 whose status text and Content-Type are the URL':
            return new MockResponse().setStatus("HTTP/1.1 200 ${leak()}").setHeader('Content-Type', "text/html; url=${leak()}")
          case 'the URL in an array':
            if (streaming) return stream("event: features\ndata: [\"${leak()}\"]\n\nevent: feature\ndata: \"${leak()}\"\n\n")
            return json("[\"${leak()}\"]")
          case 'a feature with the URL as its key':
            if (streaming) return stream("event: features\ndata: [${featureWithUrlKey()}]\n\nevent: feature\ndata: ${featureWithUrlKey()}\n\n")
            if (mode == 'snapshot') return json("{\"sha\": \"${leak()}\", \"features\": [${featureWithUrlKey()}]}")
            return json("[{\"id\": \"a1b2c3d4-0000-4000-8000-000000000001\", \"features\": [${featureWithUrlKey()}]}]")
        }

        return new MockResponse().setResponseCode(500)
      }
    }
    server.start()
  }

  static MockResponse json(String body) {
    new MockResponse().setResponseCode(200).setHeader('Content-Type', 'application/json').setBody(body)
  }

  static MockResponse stream(String body) {
    new MockResponse().setResponseCode(200).setHeader('Content-Type', 'text/event-stream').setBody(body)
  }

  def cleanup() {
    config?.close()
    recorder.stop()
    FeatureHubEnvironment.setSource(null)
    server.shutdown()
  }

  int closedPort() {
    def closed = new MockWebServer()
    closed.start()
    def port = closed.port
    closed.shutdown()
    return port
  }

  String host(String how) {
    def port = how == 'failing to connect' ? closedPort() : server.port
    return "http://kwong:${PASSWORD}@127.0.0.1:${port}?token=${TOKEN}"
  }

  List<String> leaked(List<Throwable> errors) {
    // each error written out in full, with its stack trace, causes and suppressed errors (conformance stack-traces).
    // Java records no arguments or local variables with an error, so that is all there is
    def texts = errors.collect { e ->
      def written = new StringWriter()
      e.printStackTrace(new PrintWriter(written))
      written.toString()
    }

    // the start of the password, in any case, as parsers write host names in lowercase and rewrite the rest
    // (conformance urls-in-logs, protocol 1.28.6)
    def start = PASSWORD.substring(0, 5).toLowerCase()
    return recorder.leaks(SECRETS) + texts.findAll { text -> SECRETS.any { text.contains(it) } } +
      (recorder.lines() + texts).findAll { it.toLowerCase().contains(start) }
  }

  def "stack-traces: the check sees the key in an error's cause, or in one suppressed by it"() {
    given:
      def caused = new RuntimeException('failed', new IllegalStateException("bad URL ${leak()}"))
      def suppressed = new RuntimeException('failed')
      suppressed.addSuppressed(new IllegalStateException("bad URL ${leak()}"))
    expect:
      !leaked([caused]).isEmpty()
      !leaked([suppressed]).isEmpty()
      leaked([new RuntimeException('failed')]).isEmpty()
  }

  def "the check sees what a library writes itself: java.util.logging, standard output and standard error"() {
    when:
      java.util.logging.Logger.getLogger('okhttp3.OkHttpClient').fine("a connection to ${leak()} was leaked")
      System.out.println("printed ${leak()}")
      System.err.println("printed ${leak()}")
      java.util.logging.Logger.getLogger('okhttp3.mockwebserver.MockWebServer').info("received ${leak()}")
    then: "each is found, but not the test's own server"
      def leaks = recorder.leaks(SECRETS)
      leaks.size() == 3
      leaks.findAll { it.startsWith('printed') }.size() == 2
      leaks.every { !it.startsWith('received') }
  }

  @Unroll
  def "#connect, #how: neither the logs nor any error has the password, the query, the context or the key"() {
    given:
      mode = connect
      answer = how
      def errors = []
    when:
      try {
        if (connect == 'snapshot') {
          config = EdgeFeatureHubConfig.forFeaturesUrl("http://kwong:${PASSWORD}@127.0.0.1:${how == 'failing to connect' ? closedPort() : server.port}/api/features?token=${TOKEN}")
          config.restActive(60)
        } else {
          config = new EdgeFeatureHubConfig(host(how), API_KEY)
          if (connect == 'streaming') config.streaming()
          else if (connect == 'active polling') config.restActive(60)
          else config.restPassive(60)
        }

        config.newContext().userKey(CONTEXT_VALUE).attr('plan', 'free').build().get(2, TimeUnit.SECONDS)
        config.repository.getFeat('uni').flag
      } catch (Exception e) {
        errors << e
      }
      Thread.sleep(200)
    then:
      leaked(errors) == []
    where:
      [connect, how] << [['streaming', 'active polling', 'passive polling', 'snapshot'],
                         ['features', 'rejected', 'failing to connect', 'a page with the URL', 'the URL in an array',
                          'a 503 whose status text and Content-Type are the URL', 'a 200 whose status text and Content-Type are the URL',
                          'a feature with the URL as its key']].combinations()
  }

  @Unroll
  def "#connect, given a URL okhttp refuses (#which): neither the logs nor any error has the password, the query or the key"() {
    given:
      mode = connect
      def errors = []
    when:
      try {
        if (connect == 'snapshot') {
          config = EdgeFeatureHubConfig.forFeaturesUrl("${REFUSED[which]}/api/features?token=${TOKEN}")
          config.restActive(60)
        } else {
          config = new EdgeFeatureHubConfig("${REFUSED[which]}?token=${TOKEN}", API_KEY)
          if (connect == 'streaming') config.streaming()
          else config.restActive(60)
        }

        config.newContext().userKey(CONTEXT_VALUE).build().get(2, TimeUnit.SECONDS)
      } catch (Exception e) {
        errors << e
      }
      Thread.sleep(200)
    then:
      leaked(errors) == []
    where:
      [connect, which] << [['streaming', 'active polling', 'snapshot'], REFUSED.keySet() as List].combinations()
  }

  @Unroll
  def "an update, #how: neither the logs nor any error has the password, the query or the key"() {
    given:
      answer = how
      def errors = []
      TestClient client = null
    when:
      try {
        config = new EdgeFeatureHubConfig(REFUSED[how] ? "${REFUSED[how]}?token=${TOKEN}" : host(how), API_KEY)
        client = new TestClient(config, Duration.ofMillis(500))
        client.setFeatureState(API_KEY, 'juad', new FeatureStateUpdate().value(true))
      } catch (Exception e) {
        errors << e
      } finally {
        client?.close()
      }
    then:
      leaked(errors) == []
    where:
      how << ['features', 'rejected', 'failing to connect', 'a 503 whose status text and Content-Type are the URL'] + (REFUSED.keySet() as List)
  }
}
