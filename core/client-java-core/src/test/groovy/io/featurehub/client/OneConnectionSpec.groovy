package io.featurehub.client

import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * featurehub-protocol.yaml transport.one_connection (conformance one-connection).
 */
class OneConnectionSpec extends Specification {
  def "one-connection: 20 threads starting the same configuration at once make one edge service, which close closes"() {
    given:
      def config = new EdgeFeatureHubConfig("http://localhost", "${UUID.randomUUID()}/ling*orm")
      def made = new AtomicInteger()
      def closedCount = new AtomicInteger()
      config.setEdgeService { ->
        made.incrementAndGet()
        Thread.sleep(20) // widens the window two threads could both see none
        [contextChange: { h, s -> CompletableFuture.completedFuture(Readiness.NotReady) },
         poll: { -> CompletableFuture.completedFuture(Readiness.NotReady) },
         isClientEvaluation: { -> true }, isStopped: { -> false },
         close: { -> closedCount.incrementAndGet() }] as EdgeService
      }
      def gate = new CountDownLatch(1)
      def pool = Executors.newFixedThreadPool(20)
    when:
      def started = (1..20).collect { i ->
        pool.submit {
          gate.await()
          if (i % 2) config.newContext() else config.waitForReady(10, TimeUnit.MILLISECONDS)
        }
      }
      gate.countDown()
      started*.get(5, TimeUnit.SECONDS)
      config.close()
    then:
      made.get() == 1
      closedCount.get() == 1
    cleanup:
      pool.shutdownNow()
  }

  def "one-connection: once closed, starting it makes none"() {
    given:
      def config = new EdgeFeatureHubConfig("http://localhost", "${UUID.randomUUID()}/ling*orm")
      def made = new AtomicInteger()
      config.setEdgeService { -> made.incrementAndGet(); Mock(EdgeService) }
      config.close()
    when:
      config.newContext()
    then:
      thrown(ConfigurationClosedException)
    when:
      config.waitForReady(10, TimeUnit.MILLISECONDS)
    then:
      thrown(ConfigurationClosedException)
      made.get() == 0
  }
}
