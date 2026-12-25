package io.featurehub.client.jersey

import io.featurehub.client.ActivePollingDelegateEdgeService
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.client.PassivePollingDelegateEdgeService
import io.featurehub.client.Readiness
import io.featurehub.client.edge.EdgeRetryService
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

import jakarta.ws.rs.ProcessingException

/**
 * The Jersey polling client's wiring: the rules it follows are EdgePolling's (core EdgePollingSpec), these check
 * that what it sends and receives reaches them.
 */
class RestClientSpec extends Specification {
  FeatureService featureService
  RestClient client
  InternalFeatureRepository repo
  FeatureHubConfig config
  EdgeRetryService retryer
  Map<String, String> extraHeaders = [:]

  static final String ENV = 'b4e1d6a2-6f3c-4e8b-9a2d-0c1f2e3d4a5b'

  def setup() {
    featureService = Mock()
    repo = Mock()
    repo.applyForContext(*_) >> { a -> a[1].run(); true }
    repo.getJsonObjectMapper() >> new Jackson2ObjectMapper()
    config = Mock()
    retryer = Mock()
    config.baseUrl() >> 'http://edge.omu.co'
    config.apiKeys() >> ['ling', 'orm']
    config.isServerEvaluation() >> true
    config.getExtraHeaders() >> { extraHeaders }
    client = new RestClient(repo, featureService, config, retryer, 60)
  }

  static FeatureService.EdgeResponse answer(int status, String body = null, String etag = null) {
    return new FeatureService.EdgeResponse(status, etag, null, body)
  }

  static String body(String features = '[]', Integer pollInterval = null) {
    return """[{"id": "${ENV}", "features": ${features}${pollInterval == null ? '' : ", \"pollInterval\": ${pollInterval}"}}]"""
  }

  def "a poll asks for every API key, the context and sdk_version 2, and applies what comes back"() {
    given:
      String url
      Map<String, String> headers
    when:
      client.contextChange('userkey=ling', 'sha-ling').get()
    then:
      1 * featureService.get(_, _) >> { args -> url = args[0]; headers = args[1]; answer(200, body("""[{"id": "${UUID.randomUUID()}", "key": "kwong", "version": 1, "type": "BOOLEAN", "value": true}]""")) }
      1 * repo.updateFeatures({ it*.key == ['kwong'] && it[0].environmentId.toString() == ENV }, 'polling')
      url == 'http://edge.omu.co/features?apiKey=ling&apiKey=orm&contextSha=sha-ling&sdk_version=2'
      headers['x-featurehub'] == 'userkey=ling'
      headers['X-SDK'].startsWith('Java-Jersey')
  }

  def "the ETag of an applied response is sent with the next poll, and still after a 304"() {
    given:
      List<Map<String, String>> sent = []
    when:
      3.times { client.poll().get() }
    then:
      3 * featureService.get(_, { sent << it; true }) >>> [answer(200, body(), '"etag-isaan"'), answer(304), answer(304)]
      sent*.get('If-None-Match') == [null, '"etag-isaan"', '"etag-isaan"']
  }

  def "a pollInterval in the body replaces the interval"() {
    when:
      client.poll().get()
    then:
      1 * featureService.get(_, _) >> answer(200, body('[]', 30))
      client.currentIntervalMs() == 30_000
      client.currentInterval() == 30
  }

  def "a 236 applies the features, marks the environment stale and stops polling"() {
    when:
      client.poll().get()
      client.poll().get()
    then:
      1 * featureService.get(_, _) >> answer(236, body())
      1 * repo.updateFeatures(_, 'polling')
      1 * repo.markEnvironmentStale()
      client.stopped
  }

  def "a #status notifies failure and stops polling"() {
    when:
      client.poll().get()
      client.contextChange('userkey=orm', 'sha-orm').get()
    then:
      1 * featureService.get(_, _) >> answer(status)
      1 * repo.notify(SSEResultState.FAILURE, 'polling')
      client.stopped
    where:
      status << [400, 401, 403, 404, 429]
  }

  def "a #status, or a server that can't be reached, keeps polling and notifies nothing"() {
    given:
      repo.getReadiness() >> Readiness.Ready
    when:
      def result = client.poll().get()
      client.poll().get()
    then:
      2 * featureService.get(_, _) >>> [answer(status, 'keep silent')] >> { throw new ProcessingException('fwend') }
      0 * repo.notify(*_)
      0 * repo.updateFeatures(*_)
      !client.stopped
      result == Readiness.Ready
    where:
      status << [500, 503]
  }

  def "extra headers are sent, but never in place of the SDK's own"() {
    given:
      extraHeaders = ['X-Gateway': 'chago', 'X-FeatureHub': 'fiona', 'If-None-Match': 'tofu']
      Map<String, String> headers
    when:
      client.poll().get()
    then:
      1 * featureService.get(_, _) >> { args -> headers = args[1]; answer(500) }
      headers == ['X-Gateway': 'chago', 'X-SDK': headers['X-SDK']]
  }

  def "a server evaluated context change makes a request only for a new context"() {
    given:
      repo.getReadiness() >> Readiness.Ready
      featureService.get(_, _) >> answer(200, body(), '"etag-ling"')
      client.contextChange('plan=free,userkey=ling', 'sha-ling').get()
    expect:
      !client.needsContextChange('plan=free,userkey=ling', 'sha-ling')
      client.needsContextChange('plan=paid,userkey=ling', 'sha-paid')
  }

  def "close stops polling"() {
    when:
      client.close()
      client.poll().get()
    then:
      1 * retryer.close()
      0 * featureService.get(*_)
      client.stopped
  }

  def "closing a client closes the JAX-RS client it made, directly or through the polling wrapper"() {
    given:
      retryer.serverConnectTimeoutMs >> 5000
      retryer.serverReadTimeoutMs >> 5000
      def rest = new RestClient(repo, null, config, retryer, 60)
      def jaxrs = ((FeatureServiceImpl) rest.@client).@client
      def edge = wrapper == null ? rest : wrapper.call(rest, repo)
    expect:
      !jaxrs.closed
    when: "it is closed, twice"
      edge.close()
      edge.close()
    then:
      jaxrs.closed
    where:
      wrapper << [null, { e, r -> new PassivePollingDelegateEdgeService(e, r) },
                  { e, r -> new ActivePollingDelegateEdgeService(e, r) }]
  }

  def "what a subclass's makeClient returns is closed, and a FeatureService that was given is not"() {
    given:
      FeatureService made = Mock()
      def subclass = new RestClient(repo, null, config, retryer, 60) {
        @Override
        protected FeatureService makeClient(FeatureHubConfig c) { return made }
      }
    when:
      subclass.close()
      client.close()
    then:
      1 * made.close() >> { throw new IllegalStateException('keep silent') }
      0 * featureService.close()
      noExceptionThrown()
  }

  def "closing during a request does not wait for the answer"() {
    given: "a server that accepts connections and never answers"
      def silent = new ServerSocket(0)
      FeatureHubConfig local = Mock()
      local.baseUrl() >> "http://localhost:${silent.localPort}".toString()
      local.apiKeys() >> ['ling']
      local.getExtraHeaders() >> [:]
      retryer.serverConnectTimeoutMs >> 5000
      retryer.serverReadTimeoutMs >> 5000
      def rest = new RestClient(repo, null, local, retryer, 60)
    when:
      def poll = CompletableFuture.supplyAsync { rest.poll().get() }
      def connection = silent.accept()
      CompletableFuture.runAsync { rest.close() }.get(2, TimeUnit.SECONDS)
    then:
      !poll.done
    when:
      connection.close()
      poll.get(10, TimeUnit.SECONDS)
    then:
      noExceptionThrown()
      rest.stopped
    cleanup:
      silent?.close()
  }
}
