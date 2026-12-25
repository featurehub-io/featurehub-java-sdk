package io.featurehub.client.snapshot

import io.featurehub.client.InternalFeatureRepository
import io.featurehub.client.Readiness
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.SSEResultState
import io.featurehub.client.FeatureStateUtils
import spock.lang.Specification

import java.time.Duration

/** feature-snapshot-protocol.yaml client */
class SnapshotPollingSpec extends Specification {
  InternalFeatureRepository repo = Mock()
  static String body = '{"sha":"s1","features":[{"id":"00000000-0000-4000-8000-00000000000a","key":"ling","l":false,"version":2,"type":"BOOLEAN","value":true}]}'

  def setup() {
    repo.applyForContext(*_) >> { a -> a[1].run(); true }
    repo.getJsonObjectMapper() >> new Jackson2ObjectMapper()
  }

  SnapshotPolling polling(boolean sendContext = true, String url = 'https://my.app/api/features?app=web', Map headers = [:]) {
    new SnapshotPolling(repo, url, sendContext, { headers }, Duration.ofSeconds(30))
  }

  def "the url: its own parameters, then the context's sorted by name, a list repeated, a context name replacing the url's"() {
    expect:
      SnapshotPolling.url('https://my.app/api/features?app=web', [userkey: ['fred'], country: ['nz'], tags: ['a', 'b']]) ==
        'https://my.app/api/features?app=web&country=nz&tags=a&tags=b&userkey=fred'
      SnapshotPolling.url('https://my.app/features?country=au&app=web', [country: ['nz']]) ==
        'https://my.app/features?app=web&country=nz'
      SnapshotPolling.url('https://my.app/features', [:]) == 'https://my.app/features'
      SnapshotPolling.url('https://my.app/features', [shop: ['omu&co'], name: ['กรณ์นภัส']]) ==
        'https://my.app/features?name=%E0%B8%81%E0%B8%A3%E0%B8%93%E0%B9%8C%E0%B8%99%E0%B8%A0%E0%B8%B1%E0%B8%AA&shop=omu%26co'
  }

  def "the context comes from the x-featurehub header, and is only sent with sendContext"() {
    given:
      def sending = polling(true)
      def notSending = polling(false)
    when:
      sending.contextChange('country=nz,userkey=fred')
      notSending.contextChange('country=nz,userkey=fred')
    then:
      sending.request().url == 'https://my.app/api/features?app=web&country=nz&userkey=fred'
      notSending.request().url == 'https://my.app/api/features?app=web'
      SnapshotPolling.attributes('shop=a%26b%2Cc%20d') == [shop: ['a&b', 'c d']]
  }

  def "snapshot-client-if-none-match: a 200 is loaded and its ETag sent next time; the application's own #name is never sent"() {
    given:
      def p = polling(true, 'https://my.app/features', [(name): '"mine"', 'X-Gateway': 'orm'])
      def first = p.request()
    when:
      p.response(first, 200, '"e1"', body)
    then:
      !first.headers.keySet().any { it.equalsIgnoreCase('If-None-Match') }
      first.headers['Accept'] == 'application/json'
      1 * repo.updateFeatures({ it*.key == ['ling'] }, 'featurehub-edge')
      p.request().headers['If-None-Match'] == '"e1"'
      p.request().headers['X-Gateway'] == 'orm'
      p.request().headers.keySet().findAll { it.equalsIgnoreCase('If-None-Match') } == ['If-None-Match'] as Set
    where:
      name << ['If-None-Match', 'if-none-match']
  }

  def "headers are read for each request, so a renewed token is sent"() {
    given:
      def headers = [Authorization: 'fiona']
      def p = polling(true, 'https://my.app/features', headers)
      p.request()
    when:
      headers.Authorization = 'chago'
    then:
      p.request().headers['Authorization'] == 'chago'
  }

  def "without an ETag header, the snapshot's sha in quotes is the ETag"() {
    given:
      def p = polling()
      def req = p.request()
    when:
      p.response(req, 200, null, body)
    then:
      p.request().headers['If-None-Match'] == '"s1"'
  }

  def "client-no-sha: with neither, no ETag is kept and none is sent"() {
    given:
      def p = polling()
      def req = p.request()
    when:
      p.response(req, 200, null, '[]')
    then:
      1 * repo.updateFeatures([], 'featurehub-edge')
      !p.request().headers.containsKey('If-None-Match')
  }

  def "client-if-none-match-per-url: after a context change the first request carries no If-None-Match"() {
    given:
      def p = polling()
      p.contextChange('plan=free,userkey=ling')
      p.response(p.request(), 200, '"e1"', body)
    when:
      p.contextChange('plan=paid,userkey=ling')
    then:
      !p.request().headers.containsKey('If-None-Match')
  }

  def "client-discards-stale-context: a response that arrives after the context changed is not loaded"() {
    given:
      def p = polling()
      p.contextChange('plan=free,userkey=ling')
      def req = p.request()
    when:
      p.contextChange('plan=paid,userkey=ling')
      p.response(req, 200, '"e1"', body)
    then:
      0 * repo.updateFeatures(*_)
      p.etag == null
  }

  def "client-rejection: 4xx except 429 stops polling for good and notifies failure"() {
    given:
      def p = polling()
    when:
      p.response(p.request(), status, null, null)
    then:
      1 * repo.notify(SSEResultState.FAILURE, _)
      p.stopped
      p.request() == null
    where:
      status << [401, 408, 404, 400]
  }

  def "client-retry: 5xx and 429 change nothing, and the next poll can succeed"() {
    given:
      def p = polling()
    when:
      p.response(p.request(), status, null, 'oops')
    then:
      0 * repo.notify(*_)
      0 * repo.updateFeatures(*_)
      !p.stopped
    when:
      p.response(p.request(), 200, null, body)
    then:
      1 * repo.updateFeatures(_, 'featurehub-edge')
    where:
      status << [500, 429, 503]
  }

  def "a 200 that isn't a snapshot is an error, and nothing is loaded"() {
    given:
      def p = polling()
    when:
      p.response(p.request(), 200, '"e1"', '<html>keep silent</html>')
    then:
      thrown(SnapshotFormatException)
      0 * repo.updateFeatures(*_)
      p.etag == null
  }

  def "a context change is needed until features arrive, and for a new context when sending it"() {
    given:
      def p = polling()
      repo.getReadiness() >> Readiness.Ready
    expect:
      p.needsContextChange(null)
    when:
      p.contextChange('plan=free,userkey=ling')
      p.response(p.request(), 200, '"e1"', body)
    then:
      !p.needsContextChange('plan=free,userkey=ling')
      p.needsContextChange('plan=paid,userkey=ling')
  }

  def "a value holding a comma is sent as one value when the attributes are given"() {
    given:
      def p = polling(true, 'https://my.app/features')
      def attributes = [shop: ['Abu Chicken Kwong, Isaan'], tags: ['tofu', null, 'uni'], none: []]
      def header = FeatureStateUtils.generateXFeatureHubHeaderFromMap(attributes)
    when:
      p.contextAttributes(attributes)
      p.contextChange(header)
    then:
      p.request().url == 'https://my.app/features?shop=Abu%20Chicken%20Kwong%2C%20Isaan&tags=tofu&tags=uni'
    when: "a context the attributes are not those of"
      p.contextChange('plan=paid,userkey=ling')
    then:
      p.request().url == 'https://my.app/features?plan=paid&userkey=ling'
  }

  def "going back to a context whose features were held fetches them again, a 304 would leave the repository Stale"() {
    given:
      def p = polling(true, 'https://my.app/features')
      p.contextChange('plan=free,userkey=ling')
      p.response(p.request(), 200, '"ling"', body)
    when:
      p.contextChange('plan=paid,userkey=ling')
      p.contextChange('plan=free,userkey=ling')
    then:
      !p.request().headers.containsKey('If-None-Match')
  }

  def "a rejection for a context that has since changed neither stops polling nor fails: the new context is asked for"() {
    given:
      def p = polling()
      p.contextChange('plan=free,userkey=ling')
      def req = p.request()
    when:
      p.contextChange('plan=paid,userkey=ling')
      p.response(req, 403, null, null)
    then:
      0 * repo.notify(*_)
      !p.stopped
      p.request().url.endsWith('plan=paid&userkey=ling')
  }

  def "a context can't start changing while a snapshot's features are being applied"() {
    given:
      def p = polling()
      p.contextChange('plan=free,userkey=ling')
      def applying = new java.util.concurrent.CountDownLatch(1)
      def finish = new java.util.concurrent.CountDownLatch(1)
      repo.updateFeatures(_, _) >> { applying.countDown(); finish.await(5, java.util.concurrent.TimeUnit.SECONDS) }
      def req = p.request()
      def answer = java.util.concurrent.CompletableFuture.runAsync { p.response(req, 200, '"e1"', body) }
      applying.await(5, java.util.concurrent.TimeUnit.SECONDS)
    when:
      def change = java.util.concurrent.CompletableFuture.runAsync { p.contextChange('plan=paid,userkey=ling') }
      Thread.sleep(200)
    then:
      !change.done
    when:
      finish.countDown()
      answer.get(5, java.util.concurrent.TimeUnit.SECONDS)
      change.get(5, java.util.concurrent.TimeUnit.SECONDS)
    then:
      p.etag == null
  }
}
