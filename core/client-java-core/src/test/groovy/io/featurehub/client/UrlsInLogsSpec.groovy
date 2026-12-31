package io.featurehub.client

import io.featurehub.client.edge.EdgePolling
import io.featurehub.client.edge.EdgeReconnector
import io.featurehub.client.edge.EdgeRetryService
import io.featurehub.client.edge.StreamingConnectionTracker
import io.featurehub.client.snapshot.SnapshotPolling
import io.featurehub.client.utils.SafeLog
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.SSEResultState
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * featurehub-protocol.yaml featurehub_edge.request_url.in_logs, conformance urls-in-logs: with every log level
 * recorded, nothing logged has a URL's user and password or query, an API key or a user's context, whatever
 * FeatureHub sends back and however a request fails.
 */
class UrlsInLogsSpec extends Specification {
  static final String PASSWORD = 'chago-secret'
  static final String TOKEN = 'tofu-token'
  static final String API_KEY = 'default/isaan-env/kornaphat-secret-key'
  static final String CONTEXT_VALUE = 'lingling-secret'
  static final String HEADER = "plan=free,userkey=${CONTEXT_VALUE}"
  static final String BASE = "http://kwong:${PASSWORD}@edge.omu.co:8085?token=${TOKEN}"
  // a URL with everything that must never be logged, as a damaged answer might hold it anywhere
  static final String LEAK = "http://kwong:${PASSWORD}@edge.omu.co:8085/features/${API_KEY}?token=${TOKEN}&userkey=${CONTEXT_VALUE}"
  static final List<String> SECRETS = [PASSWORD, TOKEN, 'kornaphat-secret-key', CONTEXT_VALUE]

  @Shared List<String> bodies = damagedBodies()

  LogRecorder recorder
  ClientFeatureRepository repository
  FeatureHubConfig config

  def setup() {
    recorder = new LogRecorder().start()
    repository = new ClientFeatureRepository(1)
    config = Mock(FeatureHubConfig)
    config.baseUrl() >> BASE
    config.baseUrlQuery() >> "token=${TOKEN}"
    config.apiKeys() >> [API_KEY]
    config.apiKey() >> API_KEY
    config.getRealtimeUrl() >> "http://kwong:${PASSWORD}@edge.omu.co:8085/features/${API_KEY}"
    config.getExtraHeaders() >> [:]
    config.isServerEvaluation() >> true
    config.getInternalRepository() >> repository
  }

  def cleanup() {
    recorder.stop()
    repository.close()
  }

  static String feature(Map<String, Object> fields) {
    return '{' + fields.collect { k, v -> "\"${k}\": ${v instanceof String ? '"' + v + '"' : v}" }.join(', ') + '}'
  }

  /**
   * a short text repeating the URL, ["URL"], and a feature with the URL as each one of its fields, or as its key with
   * each other field missing in turn
   */
  static List<String> damagedFeatures() {
    def good = [id: '00000000-0000-4000-8000-00000000000a', key: 'kwong_pastry', version: 1, type: 'STRING',
                value: 'always wonder', l: false]
    def damaged = []

    good.keySet().each { field ->
      def copy = new LinkedHashMap<String, Object>(good)
      copy[field] = LEAK
      damaged << feature(copy)
    }

    good.keySet().findAll { it != 'key' }.each { missing ->
      def copy = new LinkedHashMap<String, Object>(good)
      copy.key = LEAK
      copy.remove(missing)
      damaged << feature(copy)
    }

    return damaged
  }

  static List<String> damagedBodies() {
    def bodies = ["<html>Not found: ${LEAK}</html>".toString(), "[\"${LEAK}\"]".toString()]
    damagedFeatures().each { bodies << "[{\"id\": \"00000000-0000-4000-8000-000000000001\", \"features\": [${it}]}]".toString() }
    return bodies
  }

  @Unroll
  def "polling: a 200 or 236 with a damaged body (#index) logs none of the URL's secrets"() {
    given:
      def polling = new EdgePolling(repository, config, Duration.ofSeconds(60), 'Java-Test')
      polling.contextChange(HEADER, 'sha')
      def request = polling.request()
    when:
      polling.response(request, 200, null, body)
      polling.response(polling.request(), 236, null, body)
    then:
      recorder.leaks(SECRETS) == []
    where:
      body << bodies
      index = bodies.indexOf(body)
  }

  def "polling: a request that fails, or a URL the HTTP client refuses, logs none of the URL's secrets"() {
    given:
      def polling = new EdgePolling(repository, config, Duration.ofSeconds(60), 'Java-Test')
      polling.contextChange(HEADER, 'sha')
    when:
      polling.failure(polling.request(), new IOException("unable to connect to ${LEAK}"))
      polling.failure(polling.request(), new IllegalArgumentException("Invalid URL host: \"${LEAK}\"",
        new RuntimeException(LEAK)))
      polling.response(polling.request(), 401, null, LEAK)
      polling.response(polling.request(), 503, null, LEAK)
    then:
      recorder.leaks(SECRETS) == []
  }

  @Unroll
  def "streaming: a #type event with damaged data (#index) logs none of the URL's secrets"() {
    given:
      def retryer = Mock(EdgeRetryService)
      retryer.fromValue(_) >> { String v -> SSEResultState.fromValue(v) }
      def tracker = new StreamingConnectionTracker<String>(repository, config, retryer, { 0L } as java.util.function.LongSupplier)
      def connection = tracker.contextChange(HEADER, new CompletableFuture<Readiness>()).connection
      tracker.attach(connection, 'free')
    when:
      tracker.process(connection, Mock(EdgeReconnector), type, '1', data)
    then:
      recorder.leaks(SECRETS) == []
    where:
      [type, data] << [['features', 'feature', 'delete_feature', 'config', 'failure', 'ack', 'bye', LEAK],
                       [LEAK, "[\"${LEAK}\"]".toString()] + damagedFeatures() + damagedFeatures().collect { "[${it}]".toString() }].combinations()
      index = 0
  }

  @Unroll
  def "snapshot: a 200 with a damaged body (#index), a rejection and a failure log none of the URL's secrets"() {
    given:
      def snapshot = new SnapshotPolling(repository, LEAK, true, { [:] }, Duration.ofSeconds(30))
      snapshot.contextChange(HEADER)
      def errors = []
    when: "a body that is not a snapshot is an error the client hands back as a failure, as the clients do"
      def request = snapshot.request()
      try {
        snapshot.response(request, 200, null, body)
      } catch (RuntimeException e) {
        errors << e
        snapshot.failure(request, e)
      }
      snapshot.response(snapshot.request(), 403, null, body)
      snapshot.failure(snapshot.request(), new IOException("unable to connect to ${LEAK}"))
    then: "neither the logs nor the error's text, or its causes', have any of them"
      recorder.leaks(SECRETS) == []
      errors.collect { e -> [e] + (e.cause ? [e.cause] : []) }.flatten().findAll { e -> SECRETS.any { e.toString().contains(it) } } == []
    where:
      body << bodies + damagedFeatures().collect { "{\"sha\": \"s1\", \"features\": [${it}]}".toString() } +
        ["{\"sha\": \"${LEAK}\", \"features\": \"${LEAK}\"}".toString()]
      index = 0
  }

  def "reading a feature whose value is not what its type needs logs none of its value"() {
    given:
      def state = new io.featurehub.sse.model.FeatureState().id(UUID.randomUUID()).key('juad').version(1L)
        .type(FeatureValueType.NUMBER).value(LEAK)
      def json = new io.featurehub.sse.model.FeatureState().id(UUID.randomUUID()).key('fwend').version(1L)
        .type(FeatureValueType.JSON).value("{\"url\": \"${LEAK}\"".toString())
      repository.updateFeatures([state, json], 'test')
    when:
      repository.getFeat('juad').number
      repository.getFeat('fwend').getJson(Map)
    then:
      recorder.leaks(SECRETS) == []
  }

  def "the context a feature is evaluated with is not logged"() {
    given:
      def state = new io.featurehub.sse.model.FeatureState().id(UUID.randomUUID()).key('uni').version(1L)
        .type(FeatureValueType.BOOLEAN).value(true)
      repository.updateFeatures([state], 'test')
      def context = new ClientEvalFeatureContext(config, repository, Mock(EdgeService))
      context.userKey(CONTEXT_VALUE).attr('shop', LEAK)
    when:
      context.feature('uni').flag
    then:
      recorder.leaks(SECRETS) == []
  }

  def "host_name_escapes: a host name with a % in it (#url) is refused when the config is made, with nothing of it said"() {
    when:
      make(url)
    then:
      def e = thrown(FeatureHubValidationException)
      e.message.contains('host name')
      !e.message.toLowerCase().contains('chago')
      !e.message.toLowerCase().contains('kwong')
      recorder.leaks(['chago', 'Chago', 'CHAGO']).isEmpty()
    where:
      [url, make] << [['http://chago-secret%40kwong.example.com/', 'http://chago-secret%2Fx/', 'http://CHAGO-secret%c3%a9/',
                       'chago-secret%40kwong.example.com/', 'http://chago-secret%25x/', '\u0001http://chago-secret%C3%A9/',
                       'http:/\\chago-secret%C3%A9/', 'http:///chago-secret%61x/', 'https:///ling@chago-secret%C3%A9',
                       'http:chago-secret%61x/', 'http:/chago-secret%61x/', 'http://\\/chago-secret%61x/'],
                      [{ String u -> new EdgeFeatureHubConfig(u, 'a1b2c3d4-0000-4000-8000-000000000001/key') },
                       { String u -> EdgeFeatureHubConfig.forFeaturesUrl(u + 'api/features') }]].combinations()
  }

  def "the safe forms: a URL's scheme, host and port only; an error's kind; a key or version only if valid"() {
    expect:
      SafeLog.url(LEAK) == 'http://edge.omu.co:8085'
      SafeLog.url(BASE) == 'http://edge.omu.co:8085'
      SafeLog.url('https://isaan.example/api/features?userkey=ling#x') == 'https://isaan.example'
      SafeLog.url('not a url ' + LEAK).contains('cannot be read')
      SafeLog.url(null) == '(no URL)'
      // a password with no host name is read as the port (protocol 1.28.2)
      SafeLog.url('http://kwong:chago-secret/isaan/features/' + PASSWORD) == 'http://kwong'
      SafeLog.url('http://kwong:/isaan') == 'http://kwong:'
      SafeLog.url('http://[::1]:8085/isaan') == 'http://[::1]:8085'
      SafeLog.url('http://[::1]/isaan') == 'http://[::1]'
      SafeLog.url('kwong:chago-secret@kwong.example.com').contains('cannot be read')
      // protocol 1.28.3: a URL that is not valid, or not http or https, is not logged (1.28.4: nor any path)
      SafeLog.url('http://kwong:1/chago-secret@kwong.example.com/features/' + PASSWORD) == 'http://kwong:1'
      ['kwong:chago-secret/isaan', 'kwong:chago-secret', 'http:/kwong:chago-secret@kwong.example.com',
       'http:kwong:chago-secret@kwong.example.com', 'ftp://kwong:chago-secret@kwong.example.com/isaan',
       'http://kwong:chago-secret@isaan host:1/isaan'].every { SafeLog.url(it).contains('cannot be read') }
      SafeLog.url('HTTPS://isaan.example:443/api') == 'HTTPS://isaan.example:443'
      // protocol 1.28.4: an @ (or %40) anywhere after the host, the query and fragment included
      SafeLog.url('http://kwong:1/chago?secret@kwong.example.com') == 'http://kwong:1'
      SafeLog.url('http://kwong:1/chago#secret@kwong.example.com') == 'http://kwong:1'
      SafeLog.url('http://kwong:1/chago?secret%40kwong.example.com') == 'http://kwong:1'
      SafeLog.url('http://kwong:1/chago/secret%40kwong.example.com') == 'http://kwong:1'
      SafeLog.url('kwong://chago-secret/isaan').contains('cannot be read')
      SafeLog.url('//chago-secret/isaan').contains('cannot be read')
      SafeLog.url('https://isaan.example/api/features?userkey=ling') == 'https://isaan.example'
      // protocol 1.28.5: a host name with a % in it is not valid
      SafeLog.url('http://chago-secret%40kwong.example.com/').contains('cannot be read')
      SafeLog.url('http://kwong.example.com:8085/') == 'http://kwong.example.com:8085'
      // protocol 1.28.6 host_name_escapes: a host name with a % in it is refused, any case, with or without http://
      ['http://chago-secret%40kwong.example.com/', 'http://chago-secret%2Fx/', 'http://chago-secret%C3%A9/',
       'chago-secret%2fx/', 'kwong:1@chago-secret%c3%a9:8085/isaan', '//chago-secret%40kwong.example.com'].every {
        SafeLog.hostNameHasEscape(it) }
      // protocol 1.28.8: %25 too, and what a parser that strips control characters and spaces, drops tabs and line
      // breaks, and reads a backslash as a slash (OkHttp's, browsers') takes as the host name
      ['http://chago-secret%25x/', '\u0001http://chago-secret%C3%A9/', ' http://chago-secret%C3%A9/ ',
       'http:/\\chago-secret%C3%A9/', 'http:\\\\chago-secret%C3%A9\\', 'http:\\/chago-secret%C3%A9/',
       'http://chago-se\tcret%C3%A9/', 'ht\ntp://chago-secret%C3%A9/', '\\\\chago-secret%2Fx/',
       'http:chago-secret%2Fx/'].findAll { !SafeLog.hostNameHasEscape(it) } == []
      // protocol 1.28.9: any number and mix of slashes after the scheme, %61 (which libcurl would take), each with no
      // http:// too
      ['http:///chago-secret%61x/', 'https:///ling@chago-secret%C3%A9', 'http:/\\chago-secret%61x/',
       'http:\\/chago-secret%61x/', 'http:////\\chago-secret%61x/', 'chago-secret%61x/', 'ling@chago-secret%C3%A9',
       '///chago-secret%61x/'].findAll { !SafeLog.hostNameHasEscape(it) } == []
      // protocol 1.28.10: no slash or one after the scheme, and others after the first two
      ['http:chago-secret%61x/', 'http:/chago-secret%61x/', 'http://\\/chago-secret%61x/']
        .findAll { !SafeLog.hostNameHasEscape(it) } == []
      // a relative path has no host name
      ['/isaan%2Ffeatures', 'isaan/features%2F'].findAll { SafeLog.hostNameHasEscape(it) } == []
      ['http://kwong.example.com/chago%40secret?x=%40', 'http://kwong:chago%40secret@kwong.example.com/',
       'http://[fe80::1%25en0]:8085/', null].every { !SafeLog.hostNameHasEscape(it) }
      // the known limit: a password that is only digits, with no host name, is a port
      SafeLog.url('http://kwong:12345/isaan') == 'http://kwong:12345'
      SafeLog.error(new IOException(LEAK)) == 'java.io.IOException'
      SafeLog.error(new RuntimeException(LEAK, new IOException(LEAK))) == 'java.lang.RuntimeException (caused by java.io.IOException)'
      SafeLog.key('kwong_pastry-2.a') == 'kwong_pastry-2.a'
      !SafeLog.key(LEAK).contains(PASSWORD)
      !SafeLog.key('หลิงหลิง').contains('หลิง')
      SafeLog.version(3L) == '3'
      SafeLog.version('12') == '12'
      !SafeLog.version(LEAK).contains(PASSWORD)
  }
}
