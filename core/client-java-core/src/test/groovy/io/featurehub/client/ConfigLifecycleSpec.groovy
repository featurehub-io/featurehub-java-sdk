package io.featurehub.client

import io.featurehub.sse.model.FeatureState as State
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.function.Supplier

/** Waiting for a config's features, choosing its mode again, and closing it. */
class ConfigLifecycleSpec extends Specification {
  EdgeFeatureHubConfig config = new EdgeFeatureHubConfig('http://edge.omu.co', 'default/a1b2c3d4-0000-4000-8000-000000000001/ling*orm')
  EdgeService edge = Mock()
  FeatureHubClientFactory factory = Mock()

  def setup() {
    config.setEdgeSupplierFactory(factory)
  }

  def cleanup() {
    config.close()
  }

  static State ling() {
    new State().id(UUID.randomUUID()).key('ling').environmentId(UUID.randomUUID()).version(1L).l(false).type(FeatureValueType.BOOLEAN).value(true)
  }

  def "waitForReady succeeds when the connection stopped for good having given us the features"() {
    given:
      config.setEdgeService({ edge } as Supplier<EdgeService>)
      edge.poll() >> {
        config.internalRepository.updateFeatures([ling()], 'polling')
        stop(config.internalRepository)
        CompletableFuture.completedFuture(Readiness.Stale)
      }
    expect:
      config.waitForReady(1, TimeUnit.SECONDS)
      config.readiness == Readiness.Stale
    where:
      stop << [{ it.markEnvironmentStale() }, { it.notify(io.featurehub.sse.model.SSEResultState.FAILURE, 'polling') }]
  }

  def "waitForReady waits on through a context change, whose features are still to come"() {
    given:
      config.setEdgeService({ edge } as Supplier<EdgeService>)
      config.internalRepository.updateFeatures([ling()], 'polling')
      config.internalRepository.contextChanging()
    expect:
      !config.waitForReady(300, TimeUnit.MILLISECONDS)
  }

  def "waitForReady gives up at once when the connection failed before any features"() {
    given:
      config.setEdgeService({ edge } as Supplier<EdgeService>)
      config.internalRepository.notify(io.featurehub.sse.model.SSEResultState.FAILURE, 'polling')
    when:
      def start = System.nanoTime()
      def ready = config.waitForReady(5, TimeUnit.SECONDS)
    then:
      !ready
      System.nanoTime() - start < 2_000_000_000L
  }

  def "a mode chosen again after closing the connection is the one the next connection uses"() {
    given:
      List<Duration> intervals = []
      factory.createRestEdge(*_) >> { ({ intervals << config.pollInterval; edge } as Supplier<EdgeService>) }
    when:
      config.restActive(30).newContext()
      config.closeEdge()
      config.restActive(60).newContext()
    then:
      intervals == [Duration.ofSeconds(30), Duration.ofSeconds(60)]
    when:
      config.closeEdge()
      config.streaming().newContext()
    then:
      1 * factory.createSSEEdge(*_) >> ({ edge } as Supplier<EdgeService>)
  }

  def "replaced-connection: with a server evaluated key the one context uses the connection that replaced the closed one"() {
    given: "ling's config polls, then the application closes the connection and streams instead"
      def server = new EdgeFeatureHubConfig('http://edge.omu.co', 'default/a1b2c3d4-0000-4000-8000-000000000001/ling')
      FeatureHubClientFactory serverFactory = Mock()
      server.setEdgeSupplierFactory(serverFactory)
      EdgeService polling = Mock()
      EdgeService streaming = Mock()
      serverFactory.createRestEdge(*_) >> ({ polling } as Supplier<EdgeService>)
      serverFactory.createSSEEdge(*_) >> ({ streaming } as Supplier<EdgeService>)
      polling.contextChange(*_) >> CompletableFuture.completedFuture(Readiness.Ready)
      def first = server.restActive(30).newContext()
      first.userKey('ling').attr('plan', 'paid').build().get(1, TimeUnit.SECONDS)
    when:
      server.closeEdge()
      def again = server.streaming().newContext()
      again.userKey('ling').attr('plan', 'paid').build().get(1, TimeUnit.SECONDS)
    then: "it is still the one context, and its context goes to the new connection, not the closed one"
      again.is(first)
      0 * polling.contextChange(*_)
      (1.._) * streaming.contextChange('plan=paid,userkey=ling', _) >> CompletableFuture.completedFuture(Readiness.Ready)
    cleanup:
      server.close()
  }

  def "choosing a mode doesn't replace an edge service the application gave"() {
    given:
      config.setEdgeService({ edge } as Supplier<EdgeService>)
    when:
      config.restActive(30).newContext()
    then:
      0 * factory._
  }

  def "closing the config closes its stores and stops its threads, but features already held can still be read"() {
    given:
      config.setEdgeService({ edge } as Supplier<EdgeService>)
      def store = Mock(RawUpdateFeatureListener)
      def repo = config.internalRepository
      config.registerRawUpdateFeatureListener(store)
      repo.updateFeatures([ling()], 'polling')
      def context = config.newContext()
    when:
      config.close()
    then:
      1 * store.close()
      repo.executor.shutdown
      context.isEnabled('ling')
      context.userKey('orm').build().get(1, TimeUnit.SECONDS).isEnabled('ling')
  }

  def "a repository the application gave is not closed with the config, as others may be using it"() {
    given:
      def repo = new ClientFeatureRepository()
      config.setRepository(repo)
    when:
      config.close()
    then:
      !repo.executor.shutdown
    cleanup:
      repo.close()
  }
}
