package io.featurehub.okhttp

import io.featurehub.client.ClientFeatureRepository
import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.Readiness
import io.featurehub.client.snapshot.FeatureSnapshotStore
import io.featurehub.client.snapshot.SnapshotHandler
import io.featurehub.sse.model.FeatureRolloutStrategy
import io.featurehub.sse.model.FeatureRolloutStrategyAttribute
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.RolloutStrategyAttributeConditional
import io.featurehub.sse.model.RolloutStrategyFieldType
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import spock.lang.Specification

import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * snapshot-roundtrip: a server's snapshot store and handler, served over HTTP, and a features-URL config reading
 * them with the OKHttp snapshot client.
 */
class SnapshotClientSpec extends Specification {
  MockWebServer server = new MockWebServer()
  ClientFeatureRepository serverRepo
  FeatureSnapshotStore store
  SnapshotHandler handler
  List<RecordedRequest> requests = []
  EdgeFeatureHubConfig client
  UUID envId = UUID.fromString('a1b2c3d4-0000-4000-8000-0000000000aa')

  def setup() {
    def executor = Mock(ExecutorService)
    executor.execute(_) >> { Runnable r -> r.run() }
    serverRepo = new ClientFeatureRepository(executor)
    def serverConfig = Mock(FeatureHubConfig)
    serverConfig.getInternalRepository() >> serverRepo
    store = new FeatureSnapshotStore(serverConfig)
    handler = new SnapshotHandler(store, serverRepo.jsonObjectMapper)

    server.dispatcher = new Dispatcher() {
      @Override
      MockResponse dispatch(RecordedRequest request) {
        requests << request
        def answer = handler.handle(request.requestUrl.encodedQuery(), request.getHeader('If-None-Match'))
        def response = new MockResponse().setResponseCode(answer.status)
        answer.headers.each { k, v -> response.setHeader(k, v) }
        if (answer.body != null) response.setBody(answer.body)
        response
      }
    }
    server.start()

    serverRepo.updateFeatures([
      new FeatureState().id(UUID.fromString('00000000-0000-4000-8000-00000000000c')).key('kwong-pastry')
        .version(2).l(false).environmentId(envId).type(FeatureValueType.STRING).value('mango')
        .strategies([new FeatureRolloutStrategy().id('nz').value('char-siu').attributes([
          new FeatureRolloutStrategyAttribute().conditional(RolloutStrategyAttributeConditional.EQUALS)
            .fieldName('country').values(['thailand']).type(RolloutStrategyFieldType.STRING)])]),
    ], 'featurehub-edge')
  }

  def cleanup() {
    client?.close()
    server.shutdown()
  }

  def "a client that evaluates locally gets the strategies and evaluates each context itself"() {
    given: "a server that serves strategies to clients sending no context"
      handler.serveStrategiesWithoutContext(true)
      // with no query string: any parameter would be a context, which the server evaluates for
      client = EdgeFeatureHubConfig.forFeaturesUrl(server.url('/features').toString())
      client.restActive(java.time.Duration.ZERO)
    when:
      client.init().get(5, TimeUnit.SECONDS)
      def th = client.newContext().attr('country', 'thailand').build().get()
      def au = client.newContext().attr('country', 'australia').build().get()
    then:
      client.readiness == Readiness.Ready
      th.feature('kwong-pastry').string == 'char-siu'
      au.feature('kwong-pastry').string == 'mango'
      requests[0].requestUrl.toString().endsWith('/features')
      requests[0].getHeader('Accept') == 'application/json'
  }

  def "a client sending its context gets values evaluated for it, and its ETag back on the next request"() {
    given:
      client = EdgeFeatureHubConfig.forFeaturesUrl(server.url('/features').toString(), true)
      client.header('X-Gateway', 'omu&co')
      client.restActive(java.time.Duration.ZERO)
    when:
      def ctx = client.newContext().attr('country', 'thailand').build().get(5, TimeUnit.SECONDS)
    then:
      ctx.feature('kwong-pastry').string == 'char-siu'
      requests.last().requestUrl.queryParameter('country') == 'thailand'
      requests.last().getHeader('X-Gateway') == 'omu&co'
    when: "it asks again, unchanged"
      ctx.edgeService.poll().get(5, TimeUnit.SECONDS)
    then:
      requests.size() == 2
      requests.last().requestUrl.queryParameter('country') == 'thailand'
      requests.last().getHeader('If-None-Match') == store.etag([country: 'thailand'], false)
      ctx.feature('kwong-pastry').string == 'char-siu'
  }

  def "a server that has no features yet answers 503, and the client stays not ready"() {
    given:
      store.close()
      client = EdgeFeatureHubConfig.forFeaturesUrl(server.url('/features').toString())
      client.restActive(java.time.Duration.ZERO)
    when:
      client.init().get(5, TimeUnit.SECONDS)
    then:
      requests[0] != null
      client.readiness == Readiness.NotReady
  }
}
