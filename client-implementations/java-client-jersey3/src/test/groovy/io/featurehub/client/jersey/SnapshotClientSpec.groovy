package io.featurehub.client.jersey

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.client.Readiness
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification

/** feature-snapshot-protocol.yaml client, through Jersey's FeatureService */
class SnapshotClientSpec extends Specification {
  FeatureService service = Mock()
  InternalFeatureRepository repo = Mock()
  static String body = '{"sha":"s1","features":[{"id":"00000000-0000-4000-8000-00000000000a","key":"ling","l":false,"version":2,"type":"BOOLEAN","value":true}]}'

  def setup() {
    repo.applyForContext(*_) >> { a -> a[1].run(); true }
    repo.getJsonObjectMapper() >> new Jackson2ObjectMapper()
    repo.getReadiness() >> Readiness.NotReady
  }

  SnapshotClient client(boolean sendContext) {
    def config = EdgeFeatureHubConfig.forFeaturesUrl('https://omu.co/features', sendContext)
    config.header('X-Gateway', 'fwend')
    new SnapshotClient(repo, config, service)
  }

  def "a context is sent as query parameters, the features loaded, and the ETag sent back"() {
    given:
      def c = client(true)
    when:
      c.contextChange('country=thailand,userkey=ling', 'sha').get()
      c.poll().get()
    then:
      1 * service.get('https://omu.co/features?country=thailand&userkey=ling',
        { it['X-Gateway'] == 'fwend' && it['Accept'] == 'application/json' && !it.containsKey('If-None-Match') }) >>
        new FeatureService.EdgeResponse(200, '"e1"', null, body)
      1 * repo.updateFeatures({ it*.key == ['ling'] }, 'featurehub-edge')
      1 * service.get('https://omu.co/features?country=thailand&userkey=ling', { it['If-None-Match'] == '"e1"' }) >>
        new FeatureService.EdgeResponse(304, '"e1"', null, null)
  }

  def "without sendContext the url is unchanged, a rejection stops it for good, and a network error is retried"() {
    given:
      def c = client(false)
    when:
      c.contextChange('country=thailand', 'sha').get()
    then:
      1 * service.get('https://omu.co/features', _) >> { throw new RuntimeException('connection refused') }
      !c.stopped
    when:
      c.poll().get()
      c.poll().get()
    then:
      1 * service.get('https://omu.co/features', _) >> new FeatureService.EdgeResponse(403, null, null, null)
      1 * repo.notify(SSEResultState.FAILURE, _)
      c.stopped
  }

  def "FEATUREHUB_POLLING_REQ_TIMEOUT limits a request to your own server too"() {
    given: "a server that accepts connections and never answers"
      io.featurehub.client.FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_POLLING_REQ_TIMEOUT' ? '300ms' : null })
      def silent = new ServerSocket(0)
      def c = new SnapshotClient(repo, EdgeFeatureHubConfig.forFeaturesUrl("http://localhost:${silent.localPort}/features"))
    when:
      def poll = java.util.concurrent.CompletableFuture.supplyAsync { c.poll().get() }
      poll.get(5, java.util.concurrent.TimeUnit.SECONDS)
    then:
      noExceptionThrown()
      !c.stopped
    cleanup:
      io.featurehub.client.FeatureHubEnvironment.setSource(null)
      silent?.close()
      c?.close()
  }

  def "close closes the JAX-RS client it made, but not a FeatureService it was given"() {
    given:
      def own = new SnapshotClient(repo, EdgeFeatureHubConfig.forFeaturesUrl('https://omu.co/features'))
      def jaxrs = ((FeatureServiceImpl) own.@client).@client
      def given = client(false)
    when:
      own.close()
      given.close()
    then:
      jaxrs.closed
      0 * service.close()
  }
}
