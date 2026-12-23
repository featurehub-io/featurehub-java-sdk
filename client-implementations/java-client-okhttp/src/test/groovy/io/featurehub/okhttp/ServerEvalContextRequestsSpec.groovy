package io.featurehub.okhttp

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.Readiness
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import spock.lang.Specification

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Polling with a server-evaluated key, over HTTP: one context at a time (providers.context_change.single_context), and
 * at most one request for each context (transport.one_connection).
 */
class ServerEvalContextRequestsSpec extends Specification {
  MockWebServer server = new MockWebServer()
  List<String> contexts = new CopyOnWriteArrayList<>()
  EdgeFeatureHubConfig config
  volatile int ormDelayMs = 0
  volatile int ormStatus = 200
  // for the other users
  Map<String, Integer> delaysMs = new java.util.concurrent.ConcurrentHashMap<>()
  Map<String, Integer> statuses = new java.util.concurrent.ConcurrentHashMap<>()

  def setup() {
    server.dispatcher = new Dispatcher() {
      @Override
      MockResponse dispatch(RecordedRequest request) {
        def context = request.getHeader('x-featurehub')
        contexts << String.valueOf(context)
        def user = context?.replace('userkey=', '') ?: 'nobody'
        def response = new MockResponse().setResponseCode(200).setBody(
          "[{\"id\":\"a1b2c3d4-0000-4000-8000-000000000001\",\"features\":[{\"id\":\"a1b2c3d4-0000-4000-8000-0000000000f1\"," +
            "\"key\":\"whose\",\"version\":1,\"type\":\"STRING\",\"value\":\"$user\",\"l\":false}]}]")
        if (user == 'orm') {
          response.setResponseCode(ormStatus).setHeadersDelay(ormDelayMs, TimeUnit.MILLISECONDS)
        } else {
          response.setResponseCode(statuses.getOrDefault(user, 200))
            .setHeadersDelay(delaysMs.getOrDefault(user, 0), TimeUnit.MILLISECONDS)
        }
        response
      }
    }
    server.start()
    config = new EdgeFeatureHubConfig(server.url('/').toString(), 'default/a1b2c3d4-0000-4000-8000-000000000001/ling')
    config.restPassive(180)
  }

  def cleanup() {
    config?.close()
    server.shutdown()
  }

  def "single_context: after context A, while B's request is delayed, A's values are never Ready as B's (#outcome)"() {
    given:
      ormDelayMs = 1500
      ormStatus = status
      def ctx = config.newContext().userKey('ling').build().get(5, TimeUnit.SECONDS)
      assert ctx.feature('whose').string == 'ling'
      assert config.readiness == Readiness.Ready
    when: "B is asked for, and read at once"
      def building = ctx.userKey('orm').build()
    then: "the repository says at once that what it holds is not current"
      config.readiness == Readiness.Stale
    when:
      try { building.get(5, TimeUnit.SECONDS) } catch (Exception ignored) {}
    then:
      config.readiness == expected
      status != 200 || ctx.feature('whose').string == 'orm'
    where:
      outcome         | status || expected
      'B arrives'     | 200    || Readiness.Ready
      'B fails'       | 500    || Readiness.Stale
  }

  def "one_connection: a poll and a context change at the same moment make at most one request for each context"() {
    when:
      def most = (1..30).collect {
        contexts.clear()
        def edge = new EdgeFeatureHubConfig(server.url('/').toString(), 'default/a1b2c3d4-0000-4000-8000-000000000001/ling').restPassive(180)
        def gate = new CountDownLatch(1)
        def poll = Thread.start { gate.await(); edge.waitForReady(3, TimeUnit.SECONDS) }
        def change = Thread.start { gate.await(); edge.newContext().userKey('kwong').build().get(5, TimeUnit.SECONDS) }
        gate.countDown()
        poll.join(5000)
        change.join(5000)
        Thread.sleep(50)
        edge.close()
        contexts.countBy { it }.values().max() ?: 0
      }
    then:
      most.every { it <= 1 }
  }

  def "several different context changes in quick succession share one request, for the last context"() {
    given:
      def ctx = config.newContext().userKey('ling').build().get(5, TimeUnit.SECONDS)
      ormDelayMs = 300
      contexts.clear()
    when:
      def building = ['orm', 'fiona', 'chago', 'uni'].collect { ctx.userKey(it).build() }
      building*.get(5, TimeUnit.SECONDS)
      Thread.sleep(100)
    then: "the first may already be on its way; the rest share one, for the last"
      contexts.size() <= 2
      contexts.last() == 'userkey=uni'
      contexts.count('userkey=uni') == 1
      ctx.feature('whose').string == 'uni'
  }

  def "direct-context-change-limit: polling a server that doesn't answer, build() finishes at its 10 second limit"() {
    given:
      def ctx = config.newContext().userKey('ling').build().get(5, TimeUnit.SECONDS)
      ormDelayMs = 14_000
    when:
      def start = System.currentTimeMillis()
      ctx.userKey('orm').build().get(20, TimeUnit.SECONDS)
      def took = System.currentTimeMillis() - start
    then:
      took >= 9_500
      took < 11_500
      config.readiness == Readiness.Stale
      ctx.feature('whose').string == 'ling'
  }

  def "direct-context-change-limit: closing the SDK ends a build() that is waiting, at once"() {
    given:
      def ctx = config.newContext().userKey('ling').build().get(5, TimeUnit.SECONDS)
      ormDelayMs = 4_000 // long after the close, and over before the server is shut down
      def building = ctx.userKey('orm').build()
      Thread.sleep(300)
    when:
      def start = System.currentTimeMillis()
      config.close()
      building.get(5, TimeUnit.SECONDS)
    then:
      System.currentTimeMillis() - start < 2_000
  }

  def "direct-context-change-limit: active polling against a 503 finishes build() by its limit, and the next poll's features are used once the server recovers"() {
    given:
      config.close()
      config = new EdgeFeatureHubConfig(server.url('/').toString(), 'default/a1b2c3d4-0000-4000-8000-000000000001/ling')
      config.restActive(5)
      def ctx = config.newContext().userKey('ling').build().get(5, TimeUnit.SECONDS)
      ormStatus = 503
    when:
      def start = System.currentTimeMillis()
      ctx.userKey('orm').build().get(20, TimeUnit.SECONDS)
    then:
      System.currentTimeMillis() - start < 10_500
      config.readiness == Readiness.Stale
      ctx.feature('whose').string == 'ling'
    when: "the server recovers"
      ormStatus = 200
      def deadline = System.currentTimeMillis() + 12_000
      while (ctx.feature('whose').string != 'orm' && System.currentTimeMillis() < deadline) { Thread.sleep(100) }
    then:
      ctx.feature('whose').string == 'orm'
      config.readiness == Readiness.Ready
  }

  def "direct-context-change-overtaken: polling, a change overtaken by another waits for the newest one's features"() {
    given:
      def ctx = config.newContext().userKey('ling').build().get(5, TimeUnit.SECONDS)
      delaysMs['kornaphat'] = 1000
      ormDelayMs = 1500
    when: "kornaphat is asked for, then orm before kornaphat's answer"
      def first = ctx.userKey('kornaphat').build()
      Thread.sleep(200)
      def second = ctx.userKey('orm').build()
      Thread.sleep(1300) // kornaphat's answer has come
    then: "neither has finished"
      !first.done
      !second.done
    when:
      first.get(5, TimeUnit.SECONDS)
      second.get(5, TimeUnit.SECONDS)
    then: "both finish once orm's features are held"
      ctx.feature('whose').string == 'orm'
      config.readiness == Readiness.Ready
  }
}
