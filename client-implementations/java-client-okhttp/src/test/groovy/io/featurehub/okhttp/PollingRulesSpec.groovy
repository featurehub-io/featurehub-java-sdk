package io.featurehub.okhttp

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.FeatureHubEnvironment
import io.featurehub.client.Readiness
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * featurehub-protocol.yaml polling_transport, over HTTP: conformance stale-unreadable-body, passive-asks-again for a
 * context change and with FeatureHub's pollInterval, and waiting-zero-interval for an SDK used directly. One user,
 * ling, whose plan changes.
 */
class PollingRulesSpec extends Specification {
  static final String ENV = 'a1b2c3d4-0000-4000-8000-000000000001'

  MockWebServer server = new MockWebServer()
  List<RecordedRequest> requests = new CopyOnWriteArrayList<>()
  EdgeFeatureHubConfig config
  // the answers still to give, for every request (any plan) or for a plan, in turn; the last one is given again
  Map<String, List<MockResponse>> answers = [:].asSynchronized()

  def setup() {
    FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
    server.dispatcher = new Dispatcher() {
      @Override
      MockResponse dispatch(RecordedRequest request) {
        requests << request
        def header = request.getHeader('x-featurehub') ?: ''
        def plan = header.split(',').find { it.startsWith('plan=') }?.substring(5) ?: 'any'
        def list = answers[plan] ?: answers['any']
        synchronized (list) {
          return list.size() > 1 ? list.remove(0) : list[0]
        }
      }
    }
    server.start()
  }

  def cleanup() {
    config?.close()
    FeatureHubEnvironment.setSource(null)
    server.shutdown()
  }

  static MockResponse features(boolean uni, Integer pollInterval = null, int status = 200) {
    def feature = "{\"id\": \"00000000-0000-4000-8000-00000000000b\", \"key\": \"uni\", \"version\": ${uni ? 2 : 1}, \"type\": \"BOOLEAN\", \"value\": ${uni}}"
    def interval = pollInterval == null ? '' : ", \"pollInterval\": ${pollInterval}"
    new MockResponse().setResponseCode(status).setHeader('Content-Type', 'application/json')
      .setBody("[{\"id\": \"${ENV}\", \"features\": [${feature}]${interval}}]")
  }

  static MockResponse unavailable() {
    new MockResponse().setResponseCode(503)
  }

  EdgeFeatureHubConfig serverEvaluated() {
    config = new EdgeFeatureHubConfig(server.url('/').toString(), "${ENV}/kwong-pastry")
  }

  int requestsFor(String plan) {
    requests.count { (it.getHeader('x-featurehub') ?: '').contains("plan=${plan}") }
  }

  void waitFor(Closure<Boolean> condition, long ms = 3000) {
    def deadline = System.currentTimeMillis() + ms
    while (!condition() && System.currentTimeMillis() < deadline) { Thread.sleep(10) }
  }

  def "stale-unreadable-body: a 236 that is not JSON is an error and polling carries on; a 236 with features is held and polling stops"() {
    given:
      answers.any = [new MockResponse().setResponseCode(236).setBody('<html>gone to isaan</html>'),
                     features(true, null, 236)]
      config = new EdgeFeatureHubConfig(server.url('/').toString(), "default/${ENV}/kwong*pastry")
      config.restActive(Duration.ofMillis(300))
    when: "the first, unreadable, 236 has been answered"
      config.init()
      waitFor { requests.size() >= 1 }
      Thread.sleep(100)
    then: "the environment is not stale"
      config.readiness != Readiness.Stale
    when: "polling carries on, and the second 236 brings features"
      waitFor { requests.size() >= 2 && config.repository.getFeat('uni').flag != null }
      def after = requests.size()
      Thread.sleep(900)
    then: "they are held, the environment is stale and polling has stopped"
      config.repository.getFeat('uni').flag
      config.readiness == Readiness.Stale
      after == 2
      requests.size() == 2
  }

  def "passive-asks-again: a plan change whose request failed is asked for again by the first read after the interval"() {
    given: "ling on the free plan has features, and the paid plan's first request is answered 503"
      answers.free = [features(false)]
      answers.paid = [unavailable(), features(true)]
      serverEvaluated().restPassive(Duration.ofMillis(400))
      def ctx = config.newContext().userKey('ling').attr('plan', 'free').build().get(5, TimeUnit.SECONDS)
    when: "ling's plan changes, and its request fails"
      ctx.attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
      def paidRequests = requestsFor('paid')
    and: "a read before the interval has passed"
      ctx.feature('uni').flag
      Thread.sleep(100)
    then: "makes no request"
      paidRequests == 1
      requestsFor('paid') == 1
      config.readiness != Readiness.Ready
    when: "the first read after it"
      Thread.sleep(400)
      ctx.feature('uni').flag
      waitFor { config.readiness == Readiness.Ready }
    then: "asks again, and the paid plan's value is held"
      requestsFor('paid') == 2
      ctx.feature('uni').flag
  }

  def "passive-asks-again: after a failure it is FeatureHub's longer pollInterval that has to pass, not the configured one"() {
    given: "FeatureHub asks for 2 seconds, and the configured interval is 300ms"
      answers.free = [features(false, 2)]
      answers.paid = [unavailable(), features(true, 2)]
      serverEvaluated().restPassive(Duration.ofMillis(300))
      def ctx = config.newContext().userKey('ling').attr('plan', 'free').build().get(5, TimeUnit.SECONDS)
    when: "the paid plan's request fails, and a read comes after the configured interval but before FeatureHub's"
      ctx.attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
      Thread.sleep(700)
      ctx.feature('uni').flag
      Thread.sleep(100)
    then: "nothing is asked"
      requestsFor('paid') == 1
    when: "a read after FeatureHub's interval"
      Thread.sleep(1500)
      ctx.feature('uni').flag
      waitFor { config.readiness == Readiness.Ready }
    then:
      requestsFor('paid') == 2
      ctx.feature('uni').flag
  }

  def "waiting-zero-interval: with an interval of 0, a plan change whose request fails ends at once, and building it again asks again"() {
    given:
      answers.free = [features(false)]
      answers.paid = [unavailable(), features(true)]
      serverEvaluated().restPassive(Duration.ZERO)
      def ctx = config.newContext().userKey('ling').attr('plan', 'free').build().get(5, TimeUnit.SECONDS)
    when: "the paid plan's only request fails"
      def started = System.currentTimeMillis()
      ctx.attr('plan', 'paid').build().get(15, TimeUnit.SECONDS)
      def took = System.currentTimeMillis() - started
    then: "the wait ends as soon as it has, long before the 10 second limit, and the features are not ready"
      took < 3000
      config.readiness != Readiness.Ready
    when: "nothing asks again by itself"
      Thread.sleep(300)
      ctx.feature('uni').flag
      Thread.sleep(100)
    then:
      requestsFor('paid') == 1
    when: "the application builds the same context again"
      ctx.build().get(5, TimeUnit.SECONDS)
    then: "a new request is made, and its features used"
      requestsFor('paid') == 2
      config.readiness == Readiness.Ready
      ctx.feature('uni').flag
  }
}
