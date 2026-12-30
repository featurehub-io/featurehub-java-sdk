package io.featurehub.client.snapshot

import io.featurehub.client.InvalidContextException
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.FeatureState
import spock.lang.Specification

/** feature-snapshot-protocol.yaml server.endpoint */
class SnapshotHandlerSpec extends Specification {
  FeatureSnapshotStore store = Mock(FeatureSnapshotStore, constructorArgs: [configFor()])

  // a server-evaluated config, so constructing the mock attaches nothing
  private io.featurehub.client.FeatureHubConfig configFor() {
    def config = Mock(io.featurehub.client.FeatureHubConfig)
    config.getInternalRepository() >> Mock(io.featurehub.client.InternalFeatureRepository)
    config.isServerEvaluation() >> true
    config
  }
  def mapper = new Jackson2ObjectMapper()
  SnapshotHandler handler = new SnapshotHandler(store, mapper)
  def snapshot = new FeatureSnapshotStore.Snapshot(new FeatureSnapshot('abc', [new FeatureState().key('ling').version(1)]), '"abc"')

  def "query parameters are the context: a repeated name is a list, + and %20 are a space"() {
    expect:
      SnapshotHandler.parseQuery('userkey=fred&country=nz&tags=a&tags=b&shop=omu%26co&name=lingling+kwong&city=khon%20kaen') ==
        [userkey: 'fred', country: 'nz', tags: ['a', 'b'], shop: 'omu&co', name: 'lingling kwong', city: 'khon kaen']
      SnapshotHandler.parseQuery(null) == [:]
      SnapshotHandler.parseQuery('') == [:]
  }

  def "a request is answered with the snapshot, its ETag, no-cache and CORS headers"() {
    when:
      def response = handler.handle('country=nz', null)
    then:
      1 * store.etag([country: 'nz'], false) >> '"abc"'
      1 * store.featureSnapshot([country: 'nz'], false) >> snapshot
      response.status == 200
      response.headers['ETag'] == '"abc"'
      response.headers['Cache-Control'] == 'no-cache'
      response.headers['Content-Type'] == 'application/json'
      response.headers['Access-Control-Expose-Headers'] == 'ETag'
      mapper.readMapValue(response.body).sha == 'abc'
  }

  def "conditional-304: the ETag alone, weak, or in a list gets 304; another tag gets 200"() {
    given:
      store.etag(_, _) >> '"abc"'
      store.featureSnapshot(_, _) >> snapshot
    expect:
      handler.handle('country=nz', ifNoneMatch).status == status
    where:
      ifNoneMatch           || status
      '"abc"'               || 304
      'W/"abc"'             || 304
      '"xyz", "abc"'        || 304
      '*'                   || 304
      '"xyz"'               || 200
      'abc'                 || 200
  }

  def "a 304 has no body and still carries the ETag"() {
    given:
      store.etag(_, _) >> '"abc"'
    when:
      def response = handler.handle(null, '"abc"')
    then:
      0 * store.featureSnapshot(*_)
      response.body == null
      response.headers['ETag'] == '"abc"'
  }

  def "server-empty-query: no parameters evaluate by default, or serve strategies if the server chose that"() {
    when:
      handler.handle(null, null)
    then:
      1 * store.etag([:], false) >> '"abc"'
      1 * store.featureSnapshot([:], false) >> snapshot
    when:
      handler.serveStrategiesWithoutContext(true).handle('', null)
    then:
      1 * store.etag([:], true) >> '"abc"'
      1 * store.featureSnapshot([:], true) >> snapshot
  }

  def "not ready is 503, an invalid context 400"() {
    when:
      def notReady = handler.handle(null, null)
    then:
      1 * store.etag(*_) >> { throw new SnapshotNotReadyException('no features yet') }
      notReady.status == 503
    when:
      def invalid = handler.handle('userkey=ling', null)
    then:
      1 * store.etag(*_) >> { throw new InvalidContextException('bad') }
      invalid.status == 400
  }
}
