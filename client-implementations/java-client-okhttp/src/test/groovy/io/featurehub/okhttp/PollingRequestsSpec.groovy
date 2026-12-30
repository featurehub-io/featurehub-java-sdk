package io.featurehub.okhttp

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.EvaluatedFeature
import io.featurehub.client.FeatureHubEnvironment
import io.featurehub.client.usage.FeatureHubUsageValue
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import io.featurehub.client.Readiness
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** When requests are made, whole configs over HTTP: building contexts must not add to the polls. */
class PollingRequestsSpec extends Specification {
  MockWebServer server = new MockWebServer()
  List<RecordedRequest> requests = new CopyOnWriteArrayList<>()
  EdgeFeatureHubConfig config
  volatile int status = 200
  volatile String body = '[]'
  volatile int delayMs = 0

  def setup() {
    server.dispatcher = new Dispatcher() {
      @Override
      MockResponse dispatch(RecordedRequest request) {
        requests << request
        new MockResponse().setResponseCode(status).setBody(body).setHeadersDelay(delayMs, TimeUnit.MILLISECONDS)
      }
    }
    server.start()
  }

  def cleanup() {
    config?.close()
    FeatureHubEnvironment.setSource(null)
    server.shutdown()
  }

  EdgeFeatureHubConfig edge() {
    config = new EdgeFeatureHubConfig(server.url('/').toString(), 'default/a1b2c3d4-0000-4000-8000-000000000001/ling*orm')
  }

  def "building many contexts makes one request, when the answer is #answer with an interval of #seconds seconds"() {
    given:
      status = answer
      edge()
      if (active) config.restActive(seconds) else config.restPassive(seconds)
    when: "there is no ETag to say we have been answered"
      20.times { config.newContext().userKey("ling$it").build().get(5, TimeUnit.SECONDS) }
    then:
      requests.size() == 1
    where:
      answer | seconds | active
      200    | 180     | false
      500    | 180     | false
      200    | 180     | true
      500    | 180     | true
      200    | 0       | false
      500    | 0       | true
  }

  def "contexts built while the first request is in flight wait for it, and make no other"() {
    given:
      delayMs = 400
      edge().restPassive(180)
    when:
      def building = (1..2).collect { config.newContext().userKey("orm$it").build() }
      def contexts = building*.get(5, TimeUnit.SECONDS)
    then:
      contexts.size() == 2
      config.ready
      requests.size() == 1
  }

  def "a passive client whose first request failed asks again as a context is built, once the interval is up"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      status = 500
      edge().restPassive(Duration.ofMillis(300))
      config.newContext().build().get(5, TimeUnit.SECONDS)
    when:
      status = 200
      Thread.sleep(400)
      config.newContext().build().get(5, TimeUnit.SECONDS)
    then:
      requests.size() == 2
      config.ready
  }

  def "FEATUREHUB_POLLING_REQ_TIMEOUT limits a request to your own server too"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_POLLING_REQ_TIMEOUT' ? '300ms' : null })
      delayMs = 3000
      config = EdgeFeatureHubConfig.forFeaturesUrl(server.url('/features').toString())
      config.restPassive(180)
    when:
      def start = System.nanoTime()
      config.newContext().build().get(5, TimeUnit.SECONDS)
    then:
      System.nanoTime() - start < 2_000_000_000L
  }

  def "an OKHttp client the application gave the snapshot client is not shut down with it"() {
    given:
      def shared = new OkHttpClient()
      config = EdgeFeatureHubConfig.forFeaturesUrl(server.url('/features').toString())
      def client = new SnapshotClient(null, config, shared)
    when:
      client.close()
    then:
      !shared.dispatcher().executorService().isShutdown()
    cleanup:
      shared.dispatcher().executorService().shutdown()
  }

  def "a feature from your own server with no environment id can be read, and usage has the no-API-key id"() {
    given: "environmentId is optional in a snapshot"
      body = '{"features":[{"id":"00000000-0000-4000-8000-00000000000a","key":"ling","l":false,"version":1,"type":"BOOLEAN","value":true}]}'
      config = EdgeFeatureHubConfig.forFeaturesUrl(server.url('/features').toString())
      config.restPassive(180)
    when:
      def context = config.newContext().userKey('orm').build().get(5, TimeUnit.SECONDS)
    then:
      context.isEnabled('ling')
    when:
      def usage = new FeatureHubUsageValue(EvaluatedFeature.from(new FeatureState()
        .id(UUID.randomUUID()).key('ling').type(FeatureValueType.BOOLEAN), true))
    then:
      usage.environmentId == EdgeFeatureHubConfig.NO_API_KEY_ENVIRONMENT_ID
  }

  def "a server evaluated context changed during a poll is asked for once that is answered, and ends with its own features"() {
    given: "Edge evaluates kwong-pastry as the user's context, and is slow"
      def inFlight = new AtomicInteger()
      def most = new AtomicInteger()
      server.dispatcher = new Dispatcher() {
        @Override
        MockResponse dispatch(RecordedRequest request) {
          most.accumulateAndGet(inFlight.incrementAndGet(), Math.&max)
          requests << request
          Thread.sleep(150)
          inFlight.decrementAndGet()
          new MockResponse().setBody('[{"id":"a1b2c3d4-0000-4000-8000-000000000001","features":[{"id":"a1b2c3d4-0000-4000-8000-000000000002",' +
            '"key":"kwong-pastry","version":1,"type":"STRING","value":"' + request.getHeader('x-featurehub') + '"}]}]')
        }
      }
      config = new EdgeFeatureHubConfig(server.url('/').toString(), 'default/a1b2c3d4-0000-4000-8000-000000000001/lingorm')
      config.restActive(30)
      def ctx = config.newContext()
      def readiness = new CopyOnWriteArrayList()
    when:
      // a server evaluated key is for one user: ling, whose own plan changes
      def builds = ['free', 'paid', 'family', 'student', 'pro'].collect { plan ->
        def build = ctx.userKey('ling').attr('plan', plan).build()
        Thread.sleep(20)
        build
      }
      config.addReadinessListener { readiness << [it, ctx.feature('kwong-pastry').string] }
      builds*.get(5, TimeUnit.SECONDS)
    then:
      requests*.getHeader('x-featurehub') == ['plan=free,userkey=ling', 'plan=pro,userkey=ling']
      most.get() == 1
      ctx.feature('kwong-pastry').string == 'plan=pro,userkey=ling'
      !readiness.any { it[0] == Readiness.Ready && it[1] != 'plan=pro,userkey=ling' }
  }
}
