package io.featurehub.client.edge

import io.featurehub.client.FeatureHubEnvironment

import io.featurehub.sse.model.SSEResultState
import io.featurehub.client.Readiness
import io.featurehub.client.InternalFeatureRepository
import spock.lang.Specification

import java.util.concurrent.ExecutorService

class EdgeRetryerSpec extends Specification {
  ExecutorService mockExecutor
  EdgeRetryer retryer
  int backoffBaseTime
  boolean backoffAdjustBackoff
  EdgeReconnector reconnector

  def setup() {
    mockExecutor = Mock(ExecutorService)
    reconnector = Mock(EdgeReconnector)
    retryer = new EdgeRetryer(100, 100, 100, 10, 100, 100) {
      @Override
      protected ExecutorService makeExecutorService() {
        return mockExecutor
      }

      @Override
      protected void backoff(int baseTime, boolean adjustBackoff) {
        // do nothing
        backoffBaseTime = baseTime
        backoffAdjustBackoff = adjustBackoff
      }
    }

  }

  def "a new backoff should always be greater than the backoff multiplier"() {
    when: "i ask for a new backup 100 times"
      def backoffs =
        (1..100).collect { retryer.newBackoff(it) }
    then: "it is always greater"
      (1..100).each { it < backoffs[it-1] }
  }

  def "the backoff will never go above the maximum backoff"() {
    when: "i calculate the new backoff"
      def newBackoff = retryer.calculateBackoff(90, 1000)
    then:
      newBackoff <= 100
  }

  // can't test any randomness

  def "if the server says 'bye' then we will not backoff and immediately try and reconnect"() {
    when: "i send a bye event"
      retryer.edgeResult(EdgeConnectionState.SERVER_SAID_BYE, reconnector )
    then:
      1 * reconnector.reconnect()
      1 * mockExecutor.submit({ Runnable task -> task.run()})
      1 * mockExecutor.isShutdown() >> false
      0 * _
  }

  def "if the server says 'disconnect' then we will backoff with the disconnect timeout and adjust backoff"() {
    when: "i send a disconnected event"
      retryer.edgeResult(EdgeConnectionState.SERVER_WAS_DISCONNECTED, reconnector )
    then:
      backoffAdjustBackoff
      backoffBaseTime == retryer.serverDisconnectRetryMs
      1 * reconnector.reconnect()
      1 * mockExecutor.submit({ Runnable task -> task.run()})
  }

  def "if the server says 'connect timeout' then we will backoff with the connect timeout and adjust backoff"() {
    when: "i send a connect timeout event"
      retryer.edgeResult(EdgeConnectionState.SERVER_READ_TIMEOUT, reconnector )
    then:
      backoffAdjustBackoff
      backoffBaseTime == retryer.serverReadTimeoutMs
      1 * reconnector.reconnect()
      1 * mockExecutor.submit({ Runnable task -> task.run()})
  }

  def "if the server says success we shouldn't schedule any tasks"() {
    when: "i send a success event"
      retryer.edgeResult(EdgeConnectionState.SUCCESS, reconnector )
    then:
      0 * reconnector.reconnect()
      0 * mockExecutor.submit(_)
  }

  def "if the executor service is shut down, no calls are ignored"() {
    when: "i send a connect timeout event"
      retryer.edgeResult(EdgeConnectionState.SERVER_READ_TIMEOUT, reconnector )
    then:
      1 * mockExecutor.isShutdown() >> true
      0 * reconnector.reconnect()
  }

  def "if the not found is sent, then further requests are ignored"() {
    when: "i send the api not found event"
      retryer.edgeResult(EdgeConnectionState.API_KEY_NOT_FOUND, reconnector )
    and:  "i send a connect timeout event"
      retryer.edgeResult(EdgeConnectionState.SERVER_READ_TIMEOUT, reconnector )
    then:
      1 * mockExecutor.isShutdown() >> false
      0 * reconnector.reconnect()

  }

  def "a cancelled reconnect doesn't reconnect, even once it has backed off"() {
    given: "a reconnect waiting to run"
      Runnable task = null
      mockExecutor.submit(_ as Runnable) >> { Runnable r -> task = r; Mock(java.util.concurrent.Future) }
      retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
    when:
      retryer.cancelReconnects()
      task.run()
    then:
      0 * reconnector.reconnect()
  }

  def "cancelling interrupts a reconnect that is backing off, so later reconnects aren't held up behind it"() {
    given: "a real single threaded retryer, with a long backoff in progress"
      def real = new EdgeRetryer(100, 100, 100, 10, 60000, 60000)
      def reconnected = new java.util.concurrent.CountDownLatch(1)
      def stale = Mock(EdgeReconnector)
      real.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, stale)
    when: "it is cancelled and a reconnect that doesn't back off is asked for"
      real.cancelReconnects()
      real.edgeResult(EdgeConnectionState.SERVER_SAID_BYE, { reconnected.countDown() } as EdgeReconnector)
    then: "it happens straight away"
      reconnected.await(5, java.util.concurrent.TimeUnit.SECONDS)
      0 * stale.reconnect()
    cleanup:
      real.close()
  }

  def "a cancelled backoff doesn't make later backoffs longer"() {
    given: "a real retryer backing off after a connection failure"
      def real = new EdgeRetryer(100, 100, 100, 10, 60000, 60000)
      def started = new java.util.concurrent.CountDownLatch(1)
      real.executorService.submit { started.countDown() }
      real.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
      started.await(5, java.util.concurrent.TimeUnit.SECONDS)
      Thread.sleep(100) // let the backoff start
    when:
      real.cancelReconnects()
      def done = new java.util.concurrent.CountDownLatch(1)
      real.executorService.submit { done.countDown() }
      done.await(5, java.util.concurrent.TimeUnit.SECONDS)
    then:
      real.currentBackoffMultiplier == 10
      0 * reconnector.reconnect()
    cleanup:
      real.close()
  }

  def "after a #state we always wait the bye backoff before reconnecting"() {
    given:
      def real = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withByeBackoffMs(300)
        .withServerDisconnectRetryMs(0).withServerByeReconnectMs(0).build()
      def reconnected = new java.util.concurrent.CompletableFuture<Long>()
      def start = System.currentTimeMillis()
    when:
      real.edgeResult(state, { reconnected.complete(System.currentTimeMillis()) } as EdgeReconnector)
    then:
      reconnected.get(5, java.util.concurrent.TimeUnit.SECONDS) - start >= 290
    cleanup:
      real.close()
    where:
      state << [EdgeConnectionState.SERVER_SAID_BYE, EdgeConnectionState.SERVER_WAS_DISCONNECTED]
  }

  def "a cancelled disconnect backoff doesn't reconnect"() {
    given:
      def real = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withByeBackoffMs(2000).build()
      def stale = Mock(EdgeReconnector)
      real.edgeResult(EdgeConnectionState.SERVER_WAS_DISCONNECTED, stale)
    when:
      real.cancelReconnects()
      def done = new java.util.concurrent.CountDownLatch(1)
      real.executorService.submit { done.countDown() }
    then: "it stops waiting straight away"
      done.await(1, java.util.concurrent.TimeUnit.SECONDS)
      0 * stale.reconnect()
    cleanup:
      real.close()
  }

  def "a cancelled bye backoff doesn't reconnect"() {
    given:
      def real = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withByeBackoffMs(2000).build()
      def stale = Mock(EdgeReconnector)
      real.edgeResult(EdgeConnectionState.SERVER_SAID_BYE, stale)
    when:
      real.cancelReconnects()
      def done = new java.util.concurrent.CountDownLatch(1)
      real.executorService.submit { done.countDown() }
    then: "it stops waiting straight away"
      done.await(1, java.util.concurrent.TimeUnit.SECONDS)
      0 * stale.reconnect()
    cleanup:
      real.close()
  }

  def "the bye backoff defaults to 300ms and can be configured with featurehub.edge.bye-backoff-ms, but not below 100ms"() {
    when:
      def defaulted = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build()
      System.setProperty("featurehub.edge.bye-backoff-ms", "500")
      def configured = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build()
      def tooShort = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withByeBackoffMs(5).build()
    then:
      defaulted.byeBackoffMs == 300
      configured.byeBackoffMs == 500
      tooShort.byeBackoffMs == 100
    cleanup:
      System.clearProperty("featurehub.edge.bye-backoff-ms")
      defaulted?.close()
      configured?.close()
      tooShort?.close()
  }

  def "the SSE read timeout defaults to more than 5 minutes"() {
    when:
      def defaulted = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build()
    then:
      defaulted.serverReadTimeoutMs > 300_000
    cleanup:
      defaulted?.close()
  }

  def "the FEATUREHUB_SSE_* variables configure the retryer, and the builder wins over them"() {
    given:
      Map<String, String> vars = [
        FEATUREHUB_SSE_CONNECT_TIMEOUT: '2s', FEATUREHUB_SSE_READ_TIMEOUT: '7m', FEATUREHUB_SSE_INITIAL_RETRY_DELAY: '1500ms',
        FEATUREHUB_SSE_MAX_RETRY_DELAY: '2m', FEATUREHUB_SSE_BACKOFF_MULTIPLIER: '3']
      FeatureHubEnvironment.setSource({ vars[it] })
    when:
      def configured = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build()
      def overridden = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withMaximumBackoffTimeMs(1000).build()
    then:
      configured.serverConnectTimeoutMs == 2000
      configured.serverReadTimeoutMs == 420_000
      configured.initialRetryDelayMs == 1500
      configured.maximumBackoffTimeMs == 120_000
      configured.newBackoff(10) == 30
      overridden.maximumBackoffTimeMs == 1000
    cleanup:
      FeatureHubEnvironment.setSource(null)
      configured?.close()
      overridden?.close()
  }

  def "no backoff is shorter than 100ms, whatever is configured"() {
    given:
      def real = new EdgeRetryer(100, 0, 0, 0, 10, 0, 0) {}
    expect:
      real.calculateBackoff(0, 0) == 100
    cleanup:
      real.close()
  }

  def "a subclass using the constructor without a bye backoff still gets the default one"() {
    when:
      def real = new EdgeRetryer(100, 100, 100, 10, 100, 100) {}
    then:
      real.byeBackoffMs == EdgeRetryer.DEFAULT_BYE_BACKOFF_MS
      EdgeRetryer.DEFAULT_BYE_BACKOFF_MS == 300
    cleanup:
      real.close()
  }

  def "a failure event is a failure whatever the readiness: the repository decides Failed or Stale"() {
    given:
      def repository = Mock(InternalFeatureRepository)
      repository.getReadiness() >> readiness
    when:
      retryer.convertSSEState(SSEResultState.FAILURE, null, repository, null)
    then:
      1 * repository.notify(SSEResultState.FAILURE, "streaming")
    where:
      readiness << [Readiness.NotReady, Readiness.Ready]
  }

  def "a reconnect cancelled after it has started is seen as cancelled on its own thread, and only there"() {
    given: "a real retryer whose reconnect is cancelled while it is running"
      def real = new EdgeRetryer(100, 0, 0, 10, 100, 100, 0)
      def seen = new java.util.concurrent.CompletableFuture<List<Boolean>>()
      def reconnector = {
        def before = real.isReconnectCancelled()
        real.cancelReconnects()
        seen.complete([before, real.isReconnectCancelled()])
      } as EdgeReconnector
    when:
      real.edgeResult(EdgeConnectionState.SERVER_WAS_DISCONNECTED, reconnector)
    then:
      seen.get(5, java.util.concurrent.TimeUnit.SECONDS) == [false, true]
      !real.isReconnectCancelled() // this thread isn't reconnecting
    cleanup:
      real.close()
  }

  def "closing while a reconnect is backing off doesn't reconnect, and we report being stopped"() {
    given:
      def real = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withServerConnectTimeoutMs(2000).build()
      def reconnector = Mock(EdgeReconnector)
      real.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
    when:
      real.close()
      real.executorService.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS)
    then:
      0 * reconnector.reconnect()
      real.stopped
  }

  def "each consecutive failure waits the multiplier times longer than the last, up to the maximum, until one works"() {
    given: "failures 100ms, 200ms, 400ms and then the 500ms maximum apart"
      def real = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withInitialRetryDelayMs(100)
        .withBackoffGrowth(2).withMaximumBackoffTimeMs(500).build()
      def fail = {
        def reconnected = new java.util.concurrent.CountDownLatch(1)
        def start = System.nanoTime()
        real.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, { reconnected.countDown() } as EdgeReconnector)
        assert reconnected.await(5, java.util.concurrent.TimeUnit.SECONDS)
        (System.nanoTime() - start).intdiv(1_000_000)
      }
    when:
      def waits = (1..4).collect { fail() }
      real.edgeResult(EdgeConnectionState.SUCCESS, reconnector)
      def afterSuccess = fail()
    then:
      waits[0] >= 100
      waits[1] >= 200
      waits[2] >= 400
      waits[3] >= 500
      afterSuccess < 400
    cleanup:
      real.close()
  }

  def "the wait after a 5xx is longer than after a network error, unless told otherwise"() {
    when:
      def byDefault = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withInitialRetryDelayMs(2000).build()
      def told = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withServerErrorRetryDelayMs(700).build()
    then:
      byDefault.initialRetryDelayMs == 2000
      byDefault.serverErrorRetryDelayMs == 6000
      told.serverErrorRetryDelayMs == 700
    cleanup:
      byDefault?.close()
      told?.close()
  }

  def "a 5xx is backed off from its own delay, and each one longer than the last"() {
    given:
      def waits = []
      def pool = Mock(ExecutorService)
      pool.submit(_ as Runnable) >> { Runnable r -> r.run(); null }
      def retryer = new EdgeRetryer(1, 0, 0, 10, 30_000, 5000, 300, 2.0d, 1000, 4000) {
        @Override
        protected ExecutorService makeExecutorService() { return pool }

        @Override
        long calculateBackoff(int baseTime, int backoff) {
          waits << baseTime
          return 0
        }
      }
      def reconnector = Mock(EdgeReconnector)
    when:
      retryer.edgeResult(EdgeConnectionState.SERVER_ERROR, reconnector)
      retryer.edgeResult(EdgeConnectionState.SERVER_ERROR, reconnector)
      retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
    then:
      waits == [4000, 8000, 4000]
      3 * reconnector.reconnect()
  }
}
