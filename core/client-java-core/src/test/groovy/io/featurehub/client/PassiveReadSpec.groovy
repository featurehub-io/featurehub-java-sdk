package io.featurehub.client

import io.featurehub.sse.model.FeatureState as State
import io.featurehub.sse.model.FeatureValueType
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * featurehub-protocol.yaml polling_transport.passive_polling.awaiting_features (conformance passive-asks-again) and
 * polling_transport.failed_refresh (conformance failed-refresh).
 */
class PassiveReadSpec extends Specification {
  EdgeFeatureHubConfig config
  EdgeService edge

  def setup() {
    config = new EdgeFeatureHubConfig("http://localhost", "${UUID.randomUUID()}/kwong*pastry")
    config.restPassive(60)
    edge = Mock(EdgeService)
    edge.contextChange(_, _) >> CompletableFuture.completedFuture(Readiness.NotReady)
    edge.isClientEvaluation() >> true
    config.setEdgeService { -> edge }
  }

  static State ling() {
    new State().id(UUID.randomUUID()).key('ling').version(1).l(false).type(FeatureValueType.BOOLEAN).value(true)
  }

  def "failed-refresh: a custom transport whose poll throws doesn't fail the reader, who gets the value held"() {
    given:
      edge.poll() >> { throw new IllegalStateException("orm is not answering") }
      def ctx = config.newContext().build().get(1, TimeUnit.SECONDS)
      config.internalRepository.updateFeatures([ling()], 'featurehub-edge')
    when:
      def value = ctx.feature('ling').flag
    then:
      noExceptionThrown()
      value
  }

  def "awaiting_features: reading a feature that isn't held, while no features have arrived, asks for a refresh"() {
    given:
      def ctx = config.newContext().build().get(1, TimeUnit.SECONDS)
    when:
      ctx.feature('ling').flag
    then:
      1 * edge.poll() >> CompletableFuture.completedFuture(Readiness.NotReady)
  }

  def "refresh_if_stale: with features held, reading one that isn't held asks too, so a flag made since is seen"() {
    given:
      def ctx = config.newContext().build().get(1, TimeUnit.SECONDS)
      config.internalRepository.updateFeatures([ling()], 'featurehub-edge')
    when:
      ctx.feature('chago').flag
    then:
      1 * edge.poll() >> CompletableFuture.completedFuture(Readiness.Ready)
  }

  def "after setRepository, reading a feature that isn't held still asks for a refresh"() {
    given:
      def mine = new ClientFeatureRepository(1)
      config.setRepository(mine)
      def ctx = config.newContext().build().get(1, TimeUnit.SECONDS)
    when:
      ctx.feature('ling').flag
    then:
      1 * edge.poll() >> CompletableFuture.completedFuture(Readiness.NotReady)
    cleanup:
      mine.close()
  }

  def "after setRepository, reading a held feature still asks for a refresh, and usage plugins are told"() {
    given:
      def mine = new ClientFeatureRepository(1)
      def told = new java.util.concurrent.CopyOnWriteArrayList<io.featurehub.client.usage.UsageEvent>()
      config.registerUsagePlugin(new io.featurehub.client.usage.UsagePlugin() {
        @Override
        void send(io.featurehub.client.usage.UsageEvent event) { told << event }
      })
      config.setRepository(mine)
      def ctx = config.newContext().build().get(1, TimeUnit.SECONDS)
      mine.updateFeatures([ling()], 'featurehub-edge')
    when:
      ctx.feature('ling').flag
      def deadline = System.currentTimeMillis() + 2000
      while (told.empty && System.currentTimeMillis() < deadline) { Thread.sleep(10) }
    then:
      (1.._) * edge.poll() >> CompletableFuture.completedFuture(Readiness.Ready)
      !told.empty
    cleanup:
      mine.close()
  }

  def "awaiting_features: no request once the configuration is closed"() {
    given:
      def ctx = config.newContext().build().get(1, TimeUnit.SECONDS)
      config.close()
    when:
      ctx.feature('ling').flag
    then:
      0 * edge.poll()
  }

  def "passive-asks-again: after a failed first request, a read before the interval asks nothing, the first after it asks"() {
    given: "the passive delegate over a transport whose first request fails"
      def inner = Mock(EdgeService)
      long interval = TimeUnit.HOURS.toMillis(1)
      inner.currentIntervalMs() >> { interval }
      inner.isClientEvaluation() >> true
      inner.needsContextChange(_, _) >> false
      inner.contextChange(_, _) >> CompletableFuture.completedFuture(Readiness.NotReady)
      def polls = 0
      inner.poll() >> { polls++; CompletableFuture.completedFuture(Readiness.NotReady) }
      config.setEdgeService { -> new PassivePollingDelegateEdgeService(inner, config.internalRepository) }
      def ctx = config.newContext().build().get(1, TimeUnit.SECONDS)
      def first = polls
    when: "a read before the interval has passed"
      ctx.feature('ling').flag
      Thread.sleep(50)
    then:
      first == 1
      polls == 1
    when: "a read after it"
      interval = 1
      Thread.sleep(5)
      ctx.feature('ling').flag
      def deadline = System.currentTimeMillis() + 2000
      while (polls < 2 && System.currentTimeMillis() < deadline) { Thread.sleep(10) }
    then:
      polls == 2
  }
}
