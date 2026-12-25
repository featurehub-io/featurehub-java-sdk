package io.featurehub.client.jersey

import com.fasterxml.jackson.databind.ObjectMapper
import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.Readiness
import io.featurehub.client.edge.EdgeRetryService
import io.featurehub.client.edge.EdgeRetryer
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.glassfish.jersey.media.sse.EventInput
import org.glassfish.jersey.media.sse.EventOutput
import org.glassfish.jersey.media.sse.OutboundEvent
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

class JerseySSEClientSpec extends Specification {
  private static final Logger log = LoggerFactory.getLogger(JerseySSEClientSpec.class)
  Closure<EventOutput> sseClosure
  FeatureHubConfig config
  SSETestHarness harness
  EventOutput output
  JerseySSEClient edge
  ObjectMapper mapper

  def setup() {
    mapper = new ObjectMapper()
    System.setProperty("jersey.config.test.container.port", (10000 + new Random().nextInt(1000)).toString())
    harness = new SSETestHarness()
    harness.setUp()
    def actualApiKey = "${UUID.randomUUID().toString()}/345*675".toString()
    config = harness.getConfig([actualApiKey], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
      output = new EventOutput()
      return output
    })

    edge = new JerseySSEClient(null, config, EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build()) {
      @Override
      void reconnect() {
        close();
      }
    }

    config.setEdgeService { -> edge }
  }


  def cleanup() {
    harness?.tearDown()
  }

  def "A basic client connect works as expected"() {
    given:
      edge.setNotify { EventInput i ->
        output.write(new OutboundEvent.Builder().name("ack").id("1").data("hello").build())

        edge.setNotify { EventInput i1 ->
          output.write(new OutboundEvent.Builder().name("failure").id("2").data("{}").build())

          edge.setNotify {EventInput i2 ->
            output.close()
          }
        }
      }
    when:
      def future = config.newContext().build()
    then: "a client evaluated context doesn't wait for features, but they still arrive"
      future.get(5, java.util.concurrent.TimeUnit.SECONDS)
      new PollingConditions(timeout: 10).eventually { assert config.repository.readiness == Readiness.Failed }
  }

  def "a basic drop of all events goes to readiness"() {
    given:
      edge.setNotify { EventInput i ->
        output.write(new OutboundEvent.Builder().name("features").id("1").data(mapper.writeValueAsString([
          new FeatureState().id(UUID.randomUUID()).key("key").l(true).value(true).type(FeatureValueType.BOOLEAN).version(1)])).build())

        edge.setNotify { EventInput i1 ->
          output.write(new OutboundEvent.Builder().name("bye").id("2").data("{}").build())

          edge.setNotify {EventInput i2 ->
            output.close()
          }
        }
      }
    when:
      def future = config.newContext().build()
    then:
      future.get(5, java.util.concurrent.TimeUnit.SECONDS)
      new PollingConditions(timeout: 10).eventually { assert config.repository.readiness == Readiness.Ready }
      config.repository.allFeatures.size() == 1
  }

  def "a config with a stop will prevent further calls"() {
    given:
      edge.setNotify { EventInput i ->
        output.write(new OutboundEvent.Builder().name("config").id("1").data("{\"edge.stale\": true}").build())
//        edge.setNotify { EventInput i1 ->
//          output.write(new OutboundEvent.Builder().name("bye").id("2").data("{}").build())

          edge.setNotify {EventInput i2 ->
            output.close()
          }
//        }
      }
    when:
      def future = config.newContext().build()
    then:
      future.get(5, java.util.concurrent.TimeUnit.SECONDS)
      new PollingConditions(timeout: 10).eventually { assert config.repository.environmentStale }
      edge.stopped
      !config.repository.connectionFailed // stale is not a failure
      config.repository.readiness == Readiness.NotReady // no features ever arrived
  }

  def "the last event id is preserved across reconnects and cleared when the server evaluated context changes"() {
    given: "we have a server evaluated config that records the Last-Event-ID header on each connection"
      def etags = []
      def headers = []
      def serverEvalConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
        etags.add(etag)
        headers.add(featureHubAttrs?.join(","))
        output = new EventOutput()
        return output
      })
      def serverEdge = new JerseySSEClient(null, serverEvalConfig,
        EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withServerDisconnectRetryMs(1).withSseReadTimeoutTimeMs(500).build())
    and: "the server sends a feature event with an id and then disconnects"
      serverEdge.setNotify { EventInput i ->
        output.write(new OutboundEvent.Builder().name("features").id("7").data(mapper.writeValueAsString([
          new FeatureState().id(UUID.randomUUID()).key("key").l(true).value(true).type(FeatureValueType.BOOLEAN).version(1)])).build())

        serverEdge.setNotify { EventInput i1 ->
          serverEdge.setNotify(null)
          output.close()
        }
      }
    when: "we connect with one context"
      serverEdge.contextChange("plan=free,userkey=ling", "1").get()
    then: "the reconnect sends back the last event id we received"
      new PollingConditions(timeout: 10).eventually { assert etags.size() == 2 }
      etags[0] == null
      etags[1] == "7"
    when: "the context changes"
      serverEdge.contextChange("plan=paid,userkey=ling", "2")
    then: "we reconnect with the new context and no last event id"
      new PollingConditions(timeout: 10).eventually { assert headers.contains("plan=paid,userkey=ling") }
      etags[headers.indexOf("plan=paid,userkey=ling")] == null
      !serverEdge.stopped
    cleanup:
      serverEdge.close()
  }

  def "closing a client that is not connected still stops the retryer so a pending reconnect cannot connect"() {
    given:
      def retryer = Mock(EdgeRetryService)
      def client = new JerseySSEClient(null, config, retryer)
    when:
      client.close()
    then:
      1 * retryer.close()
  }

  def "when the server says bye and closes the connection the client reconnects"() {
    given: "a server that counts connections"
      def connections = 0
      def byeConfig = harness.getConfig(["${UUID.randomUUID()}/345*675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
        connections++
        output = new EventOutput()
        return output
      })
    and: "a client that reconnects quickly after a bye, but very slowly after an unexpected disconnect"
      def byeEdge = new JerseySSEClient(null, byeConfig,
        EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withServerByeReconnectMs(1).withServerDisconnectRetryMs(60000).build())
    and: "the server sends features, says bye and closes the connection"
      byeEdge.setNotify { EventInput i ->
        output.write(new OutboundEvent.Builder().name("features").id("1").data(mapper.writeValueAsString([
          new FeatureState().id(UUID.randomUUID()).key("key").l(true).value(true).type(FeatureValueType.BOOLEAN).version(1)])).build())

        byeEdge.setNotify { EventInput i1 ->
          output.write(new OutboundEvent.Builder().name("bye").id("2").data("{}").build())

          byeEdge.setNotify { EventInput i2 ->
            byeEdge.setNotify(null)
            output.close()
          }
        }
      }
    when: "we connect"
      byeEdge.poll().get()
    then: "we reconnect using the bye timing"
      new PollingConditions(timeout: 10).eventually { assert connections == 2 }
    cleanup: "close from the server first so the client's pending read returns straight away"
      output.close()
      byeEdge.close()
  }

  def "a context change while connecting discards the old context's connection"() {
    given: "a server evaluated config that records the context of each connection"
      def headers = []
      def etags = []
      def outputs = new java.util.concurrent.ConcurrentHashMap<String, EventOutput>() // added to by the server's threads
      def raceConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
        def header = featureHubAttrs?.join(",")
        headers.add(header)
        etags.add(etag)
        def out = new EventOutput()
        outputs[header] = out
        return out
      })
    and: "a client where the context changes just after the first connection is made"
      JerseySSEClient raceEdge
      def changed = false
      raceEdge = new JerseySSEClient(null, raceConfig,
        EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withServerDisconnectRetryMs(60000).build()) {
        @Override
        protected EventInput makeEventSource(String header, String lastEventId) {
          def source = super.makeEventSource(header, lastEventId)
          if (!changed) {
            changed = true
            raceEdge.contextChange("plan=paid,userkey=ling", "2")
          }
          return source
        }
      }
    and: "only the new context's connection sends features"
      raceEdge.setNotify { EventInput i ->
        raceEdge.setNotify(null)
        outputs["plan=paid,userkey=ling"].write(new OutboundEvent.Builder().name("features").id("3").data(mapper.writeValueAsString([
          new FeatureState().id(UUID.randomUUID()).key("key").l(true).value(true).type(FeatureValueType.BOOLEAN).version(1)])).build())
      }
    when: "we connect with the first context"
      raceEdge.contextChange("plan=free,userkey=ling", "1")
    then: "we end up connected to the new context only"
      new PollingConditions(timeout: 10).eventually { assert raceConfig.repository.readiness == Readiness.Ready }
      headers == ["plan=free,userkey=ling", "plan=paid,userkey=ling"]
      etags == [null, null]
    cleanup: "close from the server first so the client's pending read returns straight away"
      outputs["plan=paid,userkey=ling"]?.close()
      raceEdge.close()
  }

  def "closing the client while it is waiting for data does not block"() {
    given: "a client that will not reconnect while we are testing"
      def idleEdge = new JerseySSEClient(null, config,
        EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().withServerDisconnectRetryMs(60000).withSseReadTimeoutTimeMs(5000).build())
    and: "the server sends features and then nothing more"
      idleEdge.setNotify { EventInput i ->
        idleEdge.setNotify(null)
        output.write(new OutboundEvent.Builder().name("features").id("1").data(mapper.writeValueAsString([
          new FeatureState().id(UUID.randomUUID()).key("key").l(true).value(true).type(FeatureValueType.BOOLEAN).version(1)])).build())
      }
      idleEdge.poll().get()
    when: "we close the client while it is blocked reading"
      Thread.sleep(200)
      def start = System.currentTimeMillis()
      idleEdge.close()
      def elapsed = System.currentTimeMillis() - start
    then: "close returns straight away rather than waiting for the read to time out"
      elapsed < 2000
    cleanup:
      output?.close()
  }

  def "a readiness callback can change context without deadlocking the connection"() {
    given: "a server evaluated config"
      def outputs = new java.util.concurrent.ConcurrentHashMap<String, EventOutput>() // added to by the server's threads
      def callbackConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
        def out = new EventOutput()
        outputs[featureHubAttrs?.join(",")] = out
        return out
      })
      def callbackEdge = new JerseySSEClient(null, callbackConfig, EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build())
    and: "the server sends features"
      callbackEdge.setNotify { EventInput i ->
        callbackEdge.setNotify(null)
        outputs["plan=free,userkey=ling"].write(new OutboundEvent.Builder().name("features").id("1").data(mapper.writeValueAsString([
          new FeatureState().id(UUID.randomUUID()).key("key").l(true).value(true).type(FeatureValueType.BOOLEAN).version(1)])).build())
      }
    when: "the readiness callback (run on the connection thread) waits for another thread to change context"
      def finished = new java.util.concurrent.CompletableFuture<Boolean>()
      callbackEdge.contextChange("plan=free,userkey=ling", "1").thenRun {
        def changer = Thread.start { callbackEdge.contextChange("plan=paid,userkey=ling", "2") }
        changer.join(5000)
        finished.complete(!changer.alive)
      }
    then: "the context change was not blocked by the connection"
      finished.get(10, java.util.concurrent.TimeUnit.SECONDS)
    cleanup:
      outputs.values()*.close()
      callbackEdge.close()
  }

  // a server evaluated client whose connection executor just records what it is asked to run, so the test decides
  // when (and on which thread) connections are made
  private JerseySSEClient recordingClient(List<Runnable> submitted, Map<String, EventInput> inputs, List<String> headers,
                                          EdgeRetryService retryer, List<String> lastEventIds = []) {
    def executor = Mock(java.util.concurrent.ExecutorService)
    executor.submit(_ as Runnable) >> { Runnable r -> submitted.add(r); null }
    def serverEvalConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
      new EventOutput()
    })

    return new JerseySSEClient(null, serverEvalConfig, retryer) {
      @Override
      protected java.util.concurrent.ExecutorService connectExecutor() {
        return executor
      }

      @Override
      protected EventInput makeEventSource(String header, String lastEventId) {
        headers.add(header)
        lastEventIds.add(lastEventId)
        return inputs[header]
      }
    }
  }

  def "repeated polls, reconnects and builds of the same context before we connect only ask for one connection"() {
    given:
      def submitted = []
      def client = recordingClient(submitted, [:], [], Mock(EdgeRetryService))
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      client.poll()
      client.poll()
      client.reconnect()
      client.contextChange("plan=free,userkey=ling", "1")
    then:
      submitted.size() == 1
    when: "the context changes"
      client.contextChange("plan=paid,userkey=ling", "2")
    then: "the new context gets its own connection straight away, on its own thread"
      submitted.size() == 2
  }

  def "a connection replaced by a context change stops as soon as its read returns, so it does not hold up the new one"() {
    given: "the old context's connection gets replaced while it is reading, and then its read returns nothing"
      def submitted = []
      def headers = []
      def reads = 0
      JerseySSEClient client
      def freeInput = Mock(EventInput)
      freeInput.isClosed() >> { reads > 1 } // only stops a client that keeps reading
      freeInput.read() >> {
        reads++
        if (reads == 1) {
          client.contextChange("plan=paid,userkey=ling", "2")
        }
        null
      }
      def stopped = false
      def paidInput = Mock(EventInput)
      paidInput.read() >> { stopped = true; null }
      def retryer = Mock(EdgeRetryService)
      retryer.isStopped() >> { stopped }
      client = recordingClient(submitted, ["plan=free,userkey=ling": freeInput, "plan=paid,userkey=ling": paidInput], headers, retryer)
    when: "we connect with the first context"
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then: "the old connection read only once and the context change asked for a new one"
      reads == 1
      submitted.size() == 2
    when: "the new connection runs"
      submitted[1].run()
    then:
      headers == ["plan=free,userkey=ling", "plan=paid,userkey=ling"]
  }

  def "streaming-unreadable-event: after an event we can't read no last event id is sent, so the server sends every feature"() {
    given: "a connection that sends an event that applies and then one that fails"
      def submitted = []
      def events = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "features"; getId() >> "5"; readData() >> "data" },
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "features"; getId() >> "6"; readData() >> "bad-data" }
      ]
      def stopped = false
      def input = Mock(EventInput)
      input.read() >> {
        if (events) {
          return events.remove(0)
        }
        stopped = true // ends the connection
        null
      }
      def retryer = Mock(EdgeRetryService)
      retryer.isStopped() >> { stopped }
      retryer.fromValue("ack") >> io.featurehub.sse.model.SSEResultState.ACK
      retryer.fromValue("features") >> io.featurehub.sse.model.SSEResultState.FEATURES
      retryer.convertSSEState(io.featurehub.sse.model.SSEResultState.FEATURES, "bad-data", _, _) >> { throw new RuntimeException("JSON failed") }
      def lastEventIds = []
      def client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer, lastEventIds)
    when: "we connect, receive both events and then reconnect"
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
      stopped = false
      client.reconnect()
      submitted[1].run()
    then: "the reconnect asks for every feature"
      lastEventIds == [null, null]
  }

  def "features from a connection replaced while they were being applied don't complete the new context's wait"() {
    given: "a connection that sends features, during which the context changes"
      def submitted = []
      def events = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "features"; getId() >> "1"; readData() >> "data" }
      ]
      def input = Mock(EventInput)
      input.read() >> { events ? events.remove(0) : null }
      def retryer = Mock(EdgeRetryService)
      retryer.fromValue("features") >> io.featurehub.sse.model.SSEResultState.FEATURES
      JerseySSEClient client
      def newContext = null
      retryer.convertSSEState(io.featurehub.sse.model.SSEResultState.FEATURES, "data", _, _) >> {
        newContext = client.contextChange("plan=paid,userkey=ling", "2")
      }
      client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then: "the new context is still waiting for its own features"
      newContext != null
      !newContext.done
  }

  def "once the retryer has stopped, a context change or poll does not connect and completes immediately"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      retryer.isStopped() >> true
      def client = recordingClient(submitted, [:], [], retryer)
    when:
      def future = client.contextChange("plan=free,userkey=ling", "1")
      def polled = client.poll()
    then:
      future.done
      polled.done
      submitted.isEmpty()
  }

  // a client whose connection attempts all fail with the given exception
  private JerseySSEClient failingClient(List<Runnable> submitted, EdgeRetryService retryer, Throwable failure) {
    def executor = Mock(java.util.concurrent.ExecutorService)
    executor.submit(_ as Runnable) >> { Runnable r -> submitted.add(r); null }
    def serverEvalConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
      new EventOutput()
    })

    return new JerseySSEClient(null, serverEvalConfig, retryer) {
      @Override
      protected java.util.concurrent.ExecutorService connectExecutor() {
        return executor
      }

      @Override
      protected EventInput makeEventSource(String header, String lastEventId) {
        throw failure
      }
    }
  }

  def "if the server tells us the api key doesn't exist or we aren't allowed in, anyone waiting is told we have failed"() {
    given: "a server that rejects us"
      def submitted = []
      def stopped = false
      def retryer = Mock(EdgeRetryService)
      retryer.isStopped() >> { stopped }
      def client = failingClient(submitted, retryer, new WebApplicationException(Response.status(status).build()))
    when:
      def future = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(state, client) >> { stopped = true }
      future.done
      future.get() == Readiness.Failed
    where:
      status | state
      404    | io.featurehub.client.edge.EdgeConnectionState.API_KEY_NOT_FOUND
      400    | io.featurehub.client.edge.EdgeConnectionState.API_KEY_NOT_FOUND
      401    | io.featurehub.client.edge.EdgeConnectionState.API_KEY_NOT_FOUND // every 4xx
      403    | io.featurehub.client.edge.EdgeConnectionState.API_KEY_NOT_FOUND
      429    | io.featurehub.client.edge.EdgeConnectionState.API_KEY_NOT_FOUND
  }

  def "a failure we will retry doesn't mark us as failed, even if we never had features"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer, failure)
    when:
      def future = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(failure instanceof WebApplicationException ?
        io.featurehub.client.edge.EdgeConnectionState.SERVER_ERROR : io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      future.get() == Readiness.NotReady
      client.config.repository.readiness == Readiness.NotReady
    where:
      failure << [
        new java.net.ConnectException("refused"),
        new WebApplicationException(Response.status(503).build()),
        new WebApplicationException(Response.status(502).build())
      ]
  }

  def "an Error while connecting stops for good and releases those waiting, or is retried and they wait for the retry"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer, failure)
    when:
      def future = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
      client.poll()
    then:
      future.done == released
      submitted.size() == expectedConnections
    where:
      failure                                     | expectedConnections | released
      // a library clash can't be fixed by retrying, so we never connect again
      new NoClassDefFoundError("wrong jersey")    | 1                   | true
      // anything else we retry once the retryer has backed off, and those waiting wait for it (used_directly)
      new AssertionError("unexpected")            | 1                   | false
  }

  def "failures to connect that may go away back off from the connect timeout, as OKHttp does"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer, failure)
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(failure instanceof WebApplicationException ?
        io.featurehub.client.edge.EdgeConnectionState.SERVER_ERROR : io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.SERVER_READ_TIMEOUT, client)
    where:
      failure << [
        new WebApplicationException(Response.status(503).build()),
        new jakarta.ws.rs.ProcessingException(new java.net.SocketTimeoutException("connect timed out")),
        new jakarta.ws.rs.ProcessingException(new java.net.NoRouteToHostException("no route")),
        new RuntimeException("something else")
      ]
  }

  def "a connection attempt for an earlier context that fails doesn't count against the new context"() {
    given: "while connecting, the context changes and then the old context's attempt is rejected"
      def submitted = []
      def headers = []
      def stopped = false
      def input = Mock(EventInput)
      input.read() >> { stopped = true; null }
      def retryer = Mock(EdgeRetryService)
      retryer.isStopped() >> { stopped }
      JerseySSEClient client
      client = customClient(submitted, retryer) { String header, String lastEventId ->
        headers.add(header)
        if (headers.size() == 1) {
          client.contextChange("plan=paid,userkey=ling", "2")
          throw new WebApplicationException(Response.status(404).build())
        }
        return input
      }
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then: "the failure is ignored, and the context change has asked for a connection for the new context"
      headers == ["plan=free,userkey=ling"]
      0 * retryer.edgeResult(*_)
      submitted.size() == 2
    when:
      submitted[1].run()
    then:
      headers == ["plan=free,userkey=ling", "plan=paid,userkey=ling"]
  }

  def "closing the client while it is connecting is not reported as a failure"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      JerseySSEClient client
      client = customClient(submitted, retryer) { String header, String lastEventId ->
        client.close()
        throw new jakarta.ws.rs.ProcessingException(new InterruptedException("closed"))
      }
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      0 * retryer.edgeResult(*_)
      client.config.repository.readiness == Readiness.NotReady
  }

  def "closing the client interrupts its connection's thread, but leaves the shared pool running"() {
    given:
      def task = Mock(java.util.concurrent.Future)
      def executor = Mock(java.util.concurrent.ExecutorService)
      executor.submit(_ as Runnable) >> task
      def client = new JerseySSEClient(null, config, Mock(EdgeRetryService)) {
        @Override
        protected java.util.concurrent.ExecutorService connectExecutor() {
          return executor
        }
      }
      client.poll()
    when:
      client.close()
    then:
      1 * task.cancel(true)
      0 * executor.shutdownNow()
  }

  def "a resumed stream that is quiet until our read timeout, or until the server drops it, ended with an error"() {
    given: "a first connection that sends features and is closed, then a resumed one the server sends nothing on"
      def submitted = []
      def lastEventIds = []
      def firstClosed = false
      def firstEvents = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "features"; getId() >> "5"; readData() >> "data" }
      ]
      def first = Mock(EventInput)
      first.isClosed() >> { firstClosed }
      first.read() >> {
        if (firstEvents) {
          return firstEvents.remove(0)
        }
        firstClosed = true
        null
      }
      def secondClosed = false
      def second = Mock(EventInput)
      second.isClosed() >> { secondClosed }
      second.read() >> {
        if (serverDrops) {
          secondClosed = true
          return null
        }
        throw new jakarta.ws.rs.ProcessingException(new java.net.SocketTimeoutException("Read timed out"))
      }
      def inputs = [first, second]
      def retryer = Mock(EdgeRetryService)
      retryer.fromValue("features") >> io.featurehub.sse.model.SSEResultState.FEATURES
      // the features arrive, so the repository is ready
      retryer.convertSSEState(*_) >> { args -> args[2].updateFeatures([], "streaming") }
      def client = customClient(submitted, retryer, 0) { String header, String lastEventId ->
        lastEventIds.add(lastEventId)
        inputs.remove(0)
      }
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    when: "we reconnect, resuming from the last event id, and the stream stays open long enough to count as working"
      client.reconnect()
      submitted[1].run()
    then:
      lastEventIds == [null, "5"]
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.SERVER_WAS_DISCONNECTED, client)
      client.config.repository.readiness == Readiness.Ready
    where:
      serverDrops << [false, true] // otherwise our read times out
  }

  def "a stream that only sends an ack and is then dropped straight away backs off"() {
    given:
      def submitted = []
      def closed = false
      def events = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "ack"; getId() >> "1"; readData() >> "data" }
      ]
      def input = Mock(EventInput)
      input.isClosed() >> { closed }
      input.read() >> {
        if (events) {
          return events.remove(0)
        }
        closed = true
        null
      }
      def retryer = Mock(EdgeRetryService)
      retryer.fromValue("ack") >> io.featurehub.sse.model.SSEResultState.ACK
      def client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.SERVER_WAS_DISCONNECTED, client)
  }

  def "we don't resume with a last event id until we have the context's features"() {
    given: "a stream that sent an ack with an id, then was closed before any features"
      def submitted = []
      def closed = false
      def events = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "ack"; getId() >> "5"; readData() >> "data" }
      ]
      def input = Mock(EventInput)
      input.isClosed() >> { closed }
      input.read() >> {
        if (events) {
          return events.remove(0)
        }
        closed = true
        null
      }
      def retryer = Mock(EdgeRetryService)
      retryer.fromValue("ack") >> io.featurehub.sse.model.SSEResultState.ACK
      def lastEventIds = []
      def client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer, lastEventIds)
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    when:
      client.reconnect()
      submitted[1].run()
    then: "the server sends us everything rather than thinking we are up to date"
      lastEventIds == [null, null]
  }

  def "only the features release those waiting, so a bye or features that fail to apply leave them waiting"() {
    given:
      def submitted = []
      def stopped = false
      def laterDone = null
      def firstDone = null
      JerseySSEClient client
      def first = null
      def events = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> name; getId() >> "1"; readData() >> data }
      ]
      def input = Mock(EventInput)
      input.read() >> {
        if (events) {
          return events.remove(0)
        }
        firstDone = first.done
        laterDone = client.contextChange("plan=free,userkey=ling", "1").done
        stopped = true
        null
      }
      def retryer = Mock(EdgeRetryService)
      retryer.isStopped() >> { stopped }
      retryer.fromValue("bye") >> io.featurehub.sse.model.SSEResultState.BYE
      retryer.fromValue("features") >> io.featurehub.sse.model.SSEResultState.FEATURES
      retryer.convertSSEState(io.featurehub.sse.model.SSEResultState.FEATURES, "bad-data", _, _) >> { throw new RuntimeException("JSON failed") }
      client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
    when:
      first = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then: "a bye before the features would have them evaluate the previous context's values"
      firstDone == released
      laterDone == false
    where:
      name       | data       | released
      "bye"      | "{}"       | false
      "features" | "bad-data" | false
  }

  // a server evaluated client whose connections are made by the given closure, and whose connection executor just
  // records what it is asked to run
  private JerseySSEClient customClient(List<Runnable> submitted, EdgeRetryService retryer, Long workingMs = null,
                                       Closure<EventInput> connect) {
    def executor = Mock(java.util.concurrent.ExecutorService)
    executor.submit(_ as Runnable) >> { Runnable r -> submitted.add(r); null }
    def serverEvalConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
      new EventOutput()
    })

    return new JerseySSEClient(null, serverEvalConfig, retryer) {
      @Override
      protected java.util.concurrent.ExecutorService connectExecutor() {
        return executor
      }

      @Override
      protected long workingStreamMs() {
        return workingMs != null ? workingMs : super.workingStreamMs()
      }

      @Override
      protected EventInput makeEventSource(String header, String lastEventId) {
        return connect.call(header, lastEventId)
      }
    }
  }

  def "streaming-statuses: every 4xx, too many requests included, stops for good"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer, new WebApplicationException(Response.status(status).build()))
    when:
      def future = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.API_KEY_NOT_FOUND, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      future.done
    where:
      status << [429, 408]
  }

  def "a #status Jersey could only report as a ResponseProcessingException still stops us"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer,
        new jakarta.ws.rs.client.ResponseProcessingException(Response.status(status).build(), "unreadable body"))
    when:
      def future = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(state, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      future.done
    where:
      status | state
      404    | io.featurehub.client.edge.EdgeConnectionState.API_KEY_NOT_FOUND
      401    | io.featurehub.client.edge.EdgeConnectionState.API_KEY_NOT_FOUND
  }

  def "a 200 that is not an event stream is a failed connection, temporary like a network error"() {
    given: "e.g. a gateway's HTML page, which the event stream filter rejects"
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer,
        new jakarta.ws.rs.client.ResponseProcessingException(Response.status(200).build(), "text/html"))
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.API_KEY_NOT_FOUND, client)
  }

  def "the event stream filter takes a 200 with no Content-Type as the stream, and rejects any other type"() {
    given:
      def filter = new JerseySSEClient.EventStreamFilter()
      def headers = new jakarta.ws.rs.core.MultivaluedHashMap<String, String>()
      def response = Mock(jakarta.ws.rs.client.ClientResponseContext)
      response.getStatus() >> 200
      response.getHeaders() >> headers
      response.getHeaderString("Content-Type") >> { headers.getFirst("Content-Type") }
    when:
      filter.filter(null, response)
    then:
      headers.getFirst("Content-Type") == "text/event-stream"
    when:
      headers.putSingle("Content-Type", "text/html")
      filter.filter(null, response)
    then:
      thrown(IOException)
  }

  def "while the retryer is backing off, a poll or context build does not connect early"() {
    given: "a connection attempt that failed, so the retryer is backing off"
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer, new java.net.ConnectException("refused"))
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    when: "we are polled and a context is built before the retryer reconnects"
      def built = client.contextChange("plan=free,userkey=ling", "1")
      def polled = client.poll()
    then: "nothing connects, and the callers aren't held up as no features are coming yet"
      submitted.size() == 1
      built.done
      polled.done
    when: "the retryer reconnects"
      client.reconnect()
    then:
      submitted.size() == 2
  }

  def "a server evaluated context change while the retryer is backing off connects straight away for the new context"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer, new java.net.ConnectException("refused"))
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    when:
      def future = client.contextChange("plan=paid,userkey=ling", "2")
    then:
      submitted.size() == 2
      !future.done
    when: "the scheduled reconnect runs"
      client.reconnect()
    then: "it doesn't ask for another connection"
      submitted.size() == 2
  }

  def "once we have features, a reconnect doesn't make polls wait for the new connection to send them again"() {
    given: "a connection that sends features and then the server closes it"
      def submitted = []
      def closed = false
      def events = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "features"; getId() >> "1"; readData() >> "data" }
      ]
      def input = Mock(EventInput)
      input.isClosed() >> { closed }
      input.read() >> {
        if (events) {
          return events.remove(0)
        }
        closed = true
        null
      }
      def retryer = Mock(EdgeRetryService)
      retryer.fromValue("features") >> io.featurehub.sse.model.SSEResultState.FEATURES
      def client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    when: "the retryer reconnects, and before the new connection has sent anything we are polled"
      client.reconnect()
      def polled = client.poll()
    then:
      submitted.size() == 2
      polled.done
  }

  def "if a working stream times out while idle, it ended with an error and is backed off"() {
    given: "a connection that has sent us something, then times out"
      def submitted = []
      def events = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "features"; getId() >> "1"; readData() >> "data" }
      ]
      def input = Mock(EventInput)
      input.read() >> {
        if (events) {
          return events.remove(0)
        }
        throw new jakarta.ws.rs.ProcessingException(new java.net.SocketTimeoutException("Read timed out"))
      }
      def retryer = Mock(EdgeRetryService)
      retryer.fromValue("features") >> io.featurehub.sse.model.SSEResultState.FEATURES
      def client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.SERVER_WAS_DISCONNECTED, client)
  }

  def "if a stream fails straight away before it has sent us anything, we back off"() {
    given:
      def submitted = []
      def input = Mock(EventInput)
      input.read() >> { throw new jakarta.ws.rs.ProcessingException(new java.net.SocketTimeoutException("Read timed out")) }
      def retryer = Mock(EdgeRetryService)
      def client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.SERVER_WAS_DISCONNECTED, client)
  }

  def "used_directly: if we can't connect, anyone waiting waits for the retry's features"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer, new java.net.ConnectException("refused"))
    when:
      def future = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      !future.done
  }

  def "if the server closes the connection before sending anything, we back off, and anyone waiting waits for the retry"() {
    given: "a connection the server closes straight away"
      def submitted = []
      def closed = false
      def input = Mock(EventInput)
      input.isClosed() >> { closed }
      input.read() >> { closed = true; null }
      def retryer = Mock(EdgeRetryService)
      def client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
    when:
      def future = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then: "the stream never worked, so reconnecting straight away would loop as fast as it is closed"
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.SERVER_WAS_DISCONNECTED, client)
      !future.done
  }

  def "if the server closes the connection after sending something without a bye, it is a failure"() {
    given:
      def submitted = []
      def closed = false
      def events = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "features"; getId() >> "1"; readData() >> "data" }
      ]
      def input = Mock(EventInput)
      input.isClosed() >> { closed }
      input.read() >> {
        if (events) {
          return events.remove(0)
        }
        closed = true
        null
      }
      def retryer = Mock(EdgeRetryService)
      retryer.fromValue("features") >> io.featurehub.sse.model.SSEResultState.FEATURES
      def client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
  }

  def "a refused or unresolvable connection is recognised even when Jersey wraps it, so we back off as a connection failure"() {
    given:
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer, new jakarta.ws.rs.ProcessingException(cause))
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      1 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, client)
      0 * retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.SERVER_READ_TIMEOUT, client)
    where:
      cause << [new java.net.ConnectException("refused"), new java.net.UnknownHostException("does-not-exist")]
  }

  def "a connection made for an earlier context is not kept, even if the context has changed back since"() {
    given: "while connecting, the context changes away and back again"
      def submitted = []
      def headers = []
      def stopped = false
      def input = Mock(EventInput)
      input.read() >> { stopped = true; null }
      def retryer = Mock(EdgeRetryService)
      retryer.isStopped() >> { stopped }
      def executor = Mock(java.util.concurrent.ExecutorService)
      executor.submit(_ as Runnable) >> { Runnable r -> submitted.add(r); null }
      def serverEvalConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
        new EventOutput()
      })
      JerseySSEClient client
      client = new JerseySSEClient(null, serverEvalConfig, retryer) {
        @Override
        protected java.util.concurrent.ExecutorService connectExecutor() {
          return executor
        }

        @Override
        protected EventInput makeEventSource(String header, String lastEventId) {
          headers.add(header)
          if (headers.size() == 1) {
            client.contextChange("plan=paid,userkey=ling", "2")
            client.contextChange("plan=free,userkey=ling", "1")
          }
          return input
        }
      }
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then: "the first connection is discarded, each context change asked for its own"
      1 * input.close()
      submitted.size() == 3
    when: "the current context's connection runs"
      submitted[2].run()
    then:
      headers == ["plan=free,userkey=ling", "plan=free,userkey=ling"]
  }

  def "a server evaluated context change while the retryer is backing off cancels the retryer's reconnect"() {
    given: "the connection fails, so the retryer starts backing off"
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      def client = failingClient(submitted, retryer, new java.net.ConnectException("refused"))
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    when: "the context changes, connecting straight away"
      client.contextChange("plan=paid,userkey=ling", "2")
    then: "the old backoff can't cut a later one short, or hold a later reconnect up behind it"
      1 * retryer.cancelReconnects()
      submitted.size() == 2
  }

  def "a new context's connection isn't held up behind the old context's blocked read"() {
    given: "a connection whose read blocks until it is released"
      def release = new java.util.concurrent.CountDownLatch(1)
      def secondConnected = new java.util.concurrent.CountDownLatch(1)
      def blocked = Mock(EventInput)
      blocked.read() >> { release.await(10, java.util.concurrent.TimeUnit.SECONDS); null }
      def serverEvalConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
        new EventOutput()
      })
      def client = new JerseySSEClient(null, serverEvalConfig, Mock(EdgeRetryService)) {
        @Override
        protected EventInput makeEventSource(String header, String lastEventId) {
          if (header == "plan=free,userkey=ling") {
            return blocked
          }
          secondConnected.countDown()
          throw new java.net.ConnectException("refused")
        }
      }
      client.contextChange("plan=free,userkey=ling", "1")
    when: "the context changes while the old connection is blocked reading"
      client.contextChange("plan=paid,userkey=ling", "2")
    then: "the new context connects straight away"
      secondConnected.await(5, java.util.concurrent.TimeUnit.SECONDS)
    cleanup:
      release.countDown()
      client.close()
  }

  def "connections run on a daemon thread, so a client that is never closed doesn't keep the application running"() {
    given:
      def daemon = new java.util.concurrent.CompletableFuture<Boolean>()
      def serverEvalConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
        new EventOutput()
      })
      def client = new JerseySSEClient(null, serverEvalConfig, Mock(EdgeRetryService)) {
        @Override
        protected EventInput makeEventSource(String header, String lastEventId) {
          daemon.complete(Thread.currentThread().daemon)
          throw new java.net.ConnectException("refused")
        }
      }
    when:
      client.contextChange("plan=paid,userkey=ling", "2")
    then:
      daemon.get(5, java.util.concurrent.TimeUnit.SECONDS)
    cleanup:
      client.close()
  }

  def "connections are not held up behind the retryer while it is backing off"() {
    given: "a retryer whose thread is busy backing off"
      def retryer = EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build()
      def backingOff = new java.util.concurrent.CountDownLatch(1)
      retryer.executorService.submit { backingOff.await(10, java.util.concurrent.TimeUnit.SECONDS) }
      def connecting = new java.util.concurrent.CountDownLatch(1)
      def serverEvalConfig = harness.getConfig(["${UUID.randomUUID()}/345675".toString()], { String envId, String apiKey, List<String> featureHubAttrs, String extraConfig, String browserHubAttrs, String etag ->
        new EventOutput()
      })
      def client = new JerseySSEClient(null, serverEvalConfig, retryer) {
        @Override
        protected EventInput makeEventSource(String header, String lastEventId) {
          connecting.countDown()
          throw new java.net.ConnectException("refused")
        }
      }
    when: "the context changes"
      client.contextChange("plan=paid,userkey=ling", "2")
    then: "we connect for it straight away"
      connecting.await(5, java.util.concurrent.TimeUnit.SECONDS)
    cleanup:
      backingOff.countDown()
      client.close()
  }

  def "a server evaluated context build waits for features from a connection that hasn't sent them yet"() {
    given: "a connection that sends features after we poll"
      def submitted = []
      JerseySSEClient client
      def polled = null
      def doneBeforeFeatures = null
      def doneAfterFeatures = null
      def reads = 0
      def stopped = false
      def input = Mock(EventInput)
      input.read() >> {
        reads++
        if (reads == 1) {
          polled = client.contextChange("plan=free,userkey=ling", "1")
          doneBeforeFeatures = polled.done
          return Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "features"; getId() >> "1"; readData() >> "data" }
        }
        doneAfterFeatures = polled.done
        stopped = true
        null
      }
      def retryer = Mock(EdgeRetryService)
      retryer.isStopped() >> { stopped }
      retryer.fromValue("features") >> io.featurehub.sse.model.SSEResultState.FEATURES
      client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
    when:
      client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then:
      doneBeforeFeatures == false
      doneAfterFeatures == true
      submitted.size() == 1
  }

  def "those who start waiting on the next attempt are not released when a connection attempt fails"() {
    given: "a connection attempt that fails, and while the failure is being handled another caller starts waiting"
      def submitted = []
      def retryer = Mock(EdgeRetryService)
      JerseySSEClient client
      def later = null
      retryer.edgeResult(io.featurehub.client.edge.EdgeConnectionState.CONNECTION_FAILURE, _) >> {
        client.reconnect()
        later = client.contextChange("plan=free,userkey=ling", "1")
      }
      client = failingClient(submitted, retryer, new java.net.ConnectException("refused"))
    when:
      def first = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then: "the first caller is released, but the later one waits for the next attempt"
      first.done
      later != null
      !later.done
      submitted.size() == 2
  }

  def "an event we fail to apply leaves those waiting until the connection goes"() {
    given: "a connection that sends an event that fails to apply"
      def submitted = []
      def stopped = false
      def doneAfterFailure = null
      JerseySSEClient client
      def future = null
      def events = [
        Mock(org.glassfish.jersey.media.sse.InboundEvent) { getName() >> "features"; getId() >> "1"; readData() >> "bad-data" }
      ]
      def input = Mock(EventInput)
      input.read() >> {
        if (events) {
          return events.remove(0)
        }
        doneAfterFailure = future.done
        stopped = true
        null
      }
      def retryer = Mock(EdgeRetryService)
      retryer.isStopped() >> { stopped }
      retryer.fromValue("features") >> io.featurehub.sse.model.SSEResultState.FEATURES
      retryer.convertSSEState(*_) >> { throw new RuntimeException("JSON failed") }
      client = recordingClient(submitted, ["plan=free,userkey=ling": input], [], retryer)
    when:
      future = client.contextChange("plan=free,userkey=ling", "1")
      submitted[0].run()
    then: "the caller still waited after the failure, and was released once the connection went"
      doneAfterFailure == false
      future.done
  }

  def "closing the client also closes its JAX-RS client"() {
    given:
      def sse = new JerseySSEClient(null, config, Mock(EdgeRetryService))
    when:
      sse.close()
    then:
      new PollingConditions(timeout: 5).eventually { assert sse.client.isClosed() }
  }

//  def "basic initialization test works as expect"() {
//    given: "i have a valid url"
//      def url = new EdgeFeatureHubConfig("http://localhost:80/", "sdk-url")
//    when: "i initialize with a valid kind of sdk url"
//      def client = new JerseySSEClient(null, url, EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().build()) {
//        @Override
//        protected WebTarget makeEventSourceTarget(Client client, String sdkUrl) {
//          targetUrl = sdkUrl
//          return super.makeEventSourceTarget(client, sdkUrl)
//        }
//      }
//    then: "the urls are correctly initialize"
//      targetUrl == url.realtimeUrl
//      basePath == 'http://localhost:80'
//      sdkPartialUrl.apiKey() == 'sdk-url'
//  }
//
//  def "test the set feature sdk call"() {
//    given: "I have a mock feature service"
//      def config = new EdgeFeatureHubConfig("http://localhost:80/", "sdk-url")
//      def testApi = new TestSDKClient(config)
//    and: "i have a feature state update"
//      def update = new FeatureStateUpdate().lock(true)
//    when: "I call to set a feature"
//      testApi.setFeatureState(config.apiKey(), "key", update)
//    then:
//      mockFeatureService != null
//      1 * mockFeatureService.setFeatureState("sdk-url", "key", update)
//  }
//
//  def "test the set feature sdk call using a Feature"() {
//    given: "I have a mock feature service"
//      mockFeatureService = Mock(FeatureService)
//    and: "I have a client and mock the feature service url"
//      def client = new JerseyClient(new EdgeFeatureHubConfig("http://localhost:80/", "sdk-url2"),
//        false, new ClientFeatureRepository(1), null) {
//        @Override
//        protected FeatureService makeFeatureServiceClient(ApiClient apiClient) {
//          return mockFeatureService
//        }
//      }
//    and: "i have a feature state update"
//      def update = new FeatureStateUpdate().lock(true)
//    when: "I call to set a feature"
//      client.setFeatureState(InternalFeature.FEATURE, update)
//    then:
//      mockFeatureService != null
//      1 * mockFeatureService.setFeatureState("sdk-url2", "FEATURE", update)
//  }

//  def "a client side evaluation header does not trigger the context header to be set"() {
//    given: "i have a client with a client eval url"
//      def config = new EdgeFeatureHubConfig("http://localhost:80/", "sdk*url2")
//      def client = new JerseySSEClient(null, config, EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().build())
//    and: "we set up a server"
//      def harness = new SSETestHarness(config)
//
//    when: "i set attributes"
//      client.contextChange("fred=mary,susan", '0').get()
//    then:
//
//  }
//
//  def "a server side evaluation header does not trigger the context header to be set if it is null"() {
//    given: "i have a client with a server eval url"
//      def client = new JerseyClient(new EdgeFeatureHubConfig("http://localhost:80/", "sdk-url2"),
//        false, new ClientFeatureRepository(1), null)
//      client.neverConnect = true  // groovy is groovy
//    when: "i set attributes"
//      client.contextChange(null, '0')
//    then:
//      client.featurehubContextHeader == null
//
//  }
//
//  def "a server side evaluation header does trigger the context header to be set"() {
//    given: "i have a client with a client eval url"
//      def client = new JerseyClient(new EdgeFeatureHubConfig("http://localhost:80/", "sdk-url2"),
//        false, new ClientFeatureRepository(1), null)
//    when: "i set attributes"
//      client.contextChange("fred=mary,susan", '0')
//    then:
//      client.featurehubContextHeader != null
//  }

  def "an override of the deprecated makeEventSource() is still used, and by default it makes the connection being asked for"() {
    given:
      def asked = []
      def input = Mock(EventInput)
      def oldStyle = new JerseySSEClient(null, config, EdgeRetryer.EdgeRetryerBuilder.anEdgeRetrier().sse().build()) {
        @Override
        protected EventInput makeEventSource() {
          asked << "old"
          return super.makeEventSource()
        }

        @Override
        protected EventInput makeEventSource(String header, String lastEventId) {
          asked << "${header}/${lastEventId}".toString()
          return input
        }
      }
    when:
      oldStyle.openStream("plan=free,userkey=ling", "7")
    then:
      asked == ["old", "plan=free,userkey=ling/7"]
    cleanup:
      oldStyle.close()
  }
}
