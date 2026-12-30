package io.featurehub.client.edge

import io.featurehub.client.FeatureHubConfig
import io.featurehub.client.InternalFeatureRepository
import io.featurehub.client.Readiness
import io.featurehub.javascript.Jackson2ObjectMapper
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification

import java.util.concurrent.CompletableFuture

class StreamingConnectionTrackerSpec extends Specification {
  InternalFeatureRepository repository
  FeatureHubConfig config
  EdgeRetryService retryer
  EdgeReconnector reconnector
  StreamingConnectionTracker<String> tracker
  long shortMs = 0

  def setup() {
    repository = Mock(InternalFeatureRepository)
    repository.applyForContext(*_) >> { a -> a[1].run(); true }
    config = Mock(FeatureHubConfig)
    retryer = Mock(EdgeRetryService)
    reconnector = Mock(EdgeReconnector)
    repository.getJsonObjectMapper() >> new Jackson2ObjectMapper()
    // no connection is short unless a test says so
    tracker = new StreamingConnectionTracker<>(repository, config, retryer, { shortMs } as java.util.function.LongSupplier)
  }

  def "a client evaluated context never waits, it only claims a connection if there isn't one"() {
    given:
      config.isServerEvaluation() >> false
      def first = new CompletableFuture<Readiness>()
      def second = new CompletableFuture<Readiness>()
    when:
      def firstChange = tracker.contextChange("userkey=fred", first)
      def secondChange = tracker.contextChange("userkey=mary", second)
    then:
      first.done
      second.done
      firstChange.connection != null
      firstChange.connection.header == null // the context is never sent for client evaluated keys
      secondChange.connection == null
      secondChange.previous == null
  }

  def "a server evaluated context waits until its features arrive"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      def future = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", future).connection
      tracker.attach(connection, "free")
    expect:
      connection.header == "plan=free,userkey=ling"
      !future.done
    when:
      tracker.process(connection, reconnector, "features", "1", "data")
    then:
      future.done
  }

  def "a changed server evaluated context replaces the old connection, whose events are then ignored"() {
    given:
      config.isServerEvaluation() >> true
      def old = tracker.contextChange("plan=free,userkey=ling", new CompletableFuture<Readiness>()).connection
      tracker.attach(old, "free")
    when:
      def change = tracker.contextChange("plan=paid,userkey=ling", new CompletableFuture<Readiness>())
      tracker.process(old, reconnector, "features", "1", "data")
    then:
      change.previous == "free"
      change.connection.header == "plan=paid,userkey=ling"
      !tracker.isCurrent(old)
      0 * retryer.fromValue(_)
      !tracker.connectionLost(old, 0, reconnector)
  }

  def "replaced-connection: closed between checking it is current and applying its features, the event is not applied (#type)"() {
    given: "ling's connection, and a repository that lets the config close it just before the event is applied"
      def repo = Mock(InternalFeatureRepository)
      def t = new StreamingConnectionTracker<String>(repo, config, retryer, { shortMs } as java.util.function.LongSupplier)
      config.isServerEvaluation() >> true
      retryer.fromValue(type) >> state
      def connection = t.contextChange("plan=paid,userkey=ling", new CompletableFuture<Readiness>()).connection
      t.attach(connection, "paid")
      repo.applyForContext(*_) >> { a ->
        def closing = Thread.start { t.close() }
        closing.join(300)
        a[1].run()
        true
      }
    when:
      t.process(connection, reconnector, type, "1", "[]")
    then: "the replacement waits, or the event is not applied: here it is not"
      0 * retryer.convertSSEState(*_)
    where:
      type       | state
      'features' | SSEResultState.FEATURES
      'feature'  | SSEResultState.FEATURE
      'failure'  | SSEResultState.FAILURE
  }

  def "used_directly: a lost connection we will retry keeps those waiting for the context's features, without marking us as failed"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      def future = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("userkey=ling", future).connection
    when:
      tracker.connectionLost(connection, 503, reconnector)
    then:
      1 * retryer.edgeResult(EdgeConnectionState.SERVER_ERROR, reconnector)
      0 * repository.notify(*_)
      !future.done
    and: "nothing connects until the retryer reconnects"
      tracker.claim(false) == null
    when: "the reconnect brings the context's features"
      def reconnected = tracker.claim(true)
      tracker.attach(reconnected, "ling")
      tracker.process(reconnected, reconnector, "features", "1", "data")
    then:
      future.done
  }

  def "streaming-statuses: every 4xx means retrying is pointless, a 5xx, 1xx or 3xx is retried"() {
    given:
      config.isServerEvaluation() >> true
      def connection = tracker.claim(false)
    when:
      tracker.connectionLost(connection, status, reconnector)
    then:
      1 * retryer.edgeResult(state, reconnector)
    where:
      status | state
      400    | EdgeConnectionState.API_KEY_NOT_FOUND
      404    | EdgeConnectionState.API_KEY_NOT_FOUND
      401    | EdgeConnectionState.API_KEY_NOT_FOUND
      403    | EdgeConnectionState.API_KEY_NOT_FOUND
      429    | EdgeConnectionState.API_KEY_NOT_FOUND
      503    | EdgeConnectionState.SERVER_ERROR
      500    | EdgeConnectionState.SERVER_ERROR
      101    | EdgeConnectionState.SERVER_ERROR
      302    | EdgeConnectionState.SERVER_ERROR
  }

  def "once the retryer stops, those waiting are told we have failed"() {
    given:
      config.isServerEvaluation() >> true
      def stopped = false
      retryer.isStopped() >> { stopped }
      def readiness = Readiness.NotReady
      repository.getReadiness() >> { readiness }
      repository.notify(SSEResultState.FAILURE, "streaming") >> { readiness = Readiness.Failed }
      def future = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", future).connection
    when:
      tracker.connectionLost(connection, 404, reconnector)
    then:
      1 * retryer.edgeResult(EdgeConnectionState.API_KEY_NOT_FOUND, reconnector) >> { stopped = true }
      future.get() == Readiness.Failed
  }

  def "a failure event with no data is still recorded"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("failure") >> SSEResultState.FAILURE
      def future = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", future).connection
    when:
      tracker.process(connection, reconnector, "failure", null, null)
    then:
      1 * retryer.convertSSEState(SSEResultState.FAILURE, null, repository, _)
      1 * retryer.edgeResult(EdgeConnectionState.API_KEY_NOT_FOUND, reconnector)
      future.done
  }

  def "a server evaluated context change during a backoff connects straight away and cancels the retryer's reconnect"() {
    given:
      config.isServerEvaluation() >> true
      def connection = tracker.contextChange("plan=free,userkey=ling", new CompletableFuture<Readiness>()).connection
      tracker.connectionLost(connection, 0, reconnector)
    when:
      def change = tracker.contextChange("plan=paid,userkey=ling", new CompletableFuture<Readiness>())
    then:
      change.connection != null
      1 * retryer.cancelReconnects()
  }

  def "abandoning a connection marks us failed and releases everyone, without retrying"() {
    given:
      config.isServerEvaluation() >> true
      repository.getReadiness() >> Readiness.NotReady
      def future = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", future).connection
    when:
      tracker.abandon(connection)
    then:
      1 * repository.notify(SSEResultState.FAILURE, "streaming")
      0 * retryer.edgeResult(*_)
      future.done
      tracker.claim(false) == null
  }

  def "the last event id is only resumed from once we have the context's features"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("ack") >> SSEResultState.ACK
      retryer.fromValue("features") >> SSEResultState.FEATURES
      def connection = tracker.claim(false)
    when:
      tracker.process(connection, reconnector, "ack", "1", null)
      tracker.connectionLost(connection, 0, reconnector)
      connection = tracker.claim(true)
    then:
      connection.lastEventId == null
    when:
      tracker.process(connection, reconnector, "features", "2", "data")
      tracker.connectionLost(connection, 0, reconnector)
    then:
      tracker.claim(true).lastEventId == "2"
  }

  def "new-context-single-update: after the user's plan changes, a single feature's id is not resumed from before the new plan's full set"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      retryer.fromValue("feature") >> SSEResultState.FEATURE
      def free = tracker.contextChange("plan=free,userkey=ling", new CompletableFuture<Readiness>()).connection
      tracker.process(free, reconnector, "features", "1", "data")
      def paid = tracker.contextChange("plan=paid,userkey=ling", new CompletableFuture<Readiness>()).connection
    when:
      tracker.process(paid, reconnector, "feature", "5", "data")
      tracker.connectionLost(paid, 0, reconnector)
    then:
      tracker.claim(true).lastEventId == null
  }

  def "streaming-unreadable-event: after a #type event that can't be read no event id is kept, a later one's neither, until a full set"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      retryer.fromValue("feature") >> SSEResultState.FEATURE
      retryer.fromValue(type) >> SSEResultState.fromValue(type)
      retryer.convertSSEState(_, '{"id": "ling', _, _) >> { throw new RuntimeException("JSON failed") }
      def connection = tracker.claim(false)
    when:
      tracker.process(connection, reconnector, "features", "1", '[]')
      tracker.process(connection, reconnector, type, "2", data)
      tracker.process(connection, reconnector, "feature", "3", '{"id": "orm"}')
      tracker.connectionLost(connection, 0, reconnector)
      connection = tracker.claim(true)
    then: "the reconnection gets every feature"
      connection.lastEventId == null
    when:
      tracker.process(connection, reconnector, "features", "4", '[]')
      tracker.connectionLost(connection, 0, reconnector)
    then:
      tracker.claim(true).lastEventId == "4"
    where:
      type             | data
      "feature"        | '{"id": "ling'
      "delete_feature" | '{"id": "ling'
      "features"       | '{"id": "ling'
      "feature"        | ''
  }

  def "an ack or bye whose data can't be read changes nothing"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      retryer.fromValue("ack") >> SSEResultState.ACK
      def connection = tracker.claim(false)
    when:
      tracker.process(connection, reconnector, "features", "1", '[]')
      tracker.process(connection, reconnector, "ack", "2", '{"kwong')
      tracker.connectionLost(connection, 0, reconnector)
    then:
      tracker.claim(true).lastEventId == "2"
  }

  // a connection resumed from the features a previous connection sent, as an up to date client's is
  private StreamingConnectionTracker.Connection<String> resumedConnection() {
    retryer.fromValue("features") >> SSEResultState.FEATURES
    def first = tracker.claim(false)
    tracker.process(first, reconnector, "features", "1", "data")
    tracker.connectionLost(first, 0, reconnector)
    def resumed = tracker.claim(true)
    assert resumed.lastEventId == "1"
    return resumed
  }

  def "a quiet stream that ends without a bye ended with an error, resumed or not"() {
    given: "a resumed stream the server is up to date with, which then drops"
      config.isServerEvaluation() >> true
      def connection = resumedConnection()
      connection.opened()
    when:
      tracker.connectionLost(connection, 0, reconnector)
    then:
      0 * retryer.edgeResult(EdgeConnectionState.SUCCESS, _)
      1 * retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
  }

  def "a stream that already reported it works doesn't report success again when it is lost"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      def connection = tracker.claim(false)
    when:
      tracker.process(connection, reconnector, "features", "1", "data")
    then:
      1 * retryer.edgeResult(EdgeConnectionState.SUCCESS, reconnector)
    when:
      tracker.connectionLost(connection, 0, reconnector)
    then:
      0 * retryer.edgeResult(EdgeConnectionState.SUCCESS, _)
      1 * retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
  }

  def "a stream that never worked doesn't reset the backoff"() {
    given:
      config.isServerEvaluation() >> true
      def connection = tracker.claim(false)
    when:
      tracker.connectionLost(connection, 0, reconnector)
    then:
      0 * retryer.edgeResult(EdgeConnectionState.SUCCESS, _)
      1 * retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
  }

  def "bye-ends-cleanly: resumed streams that stay quiet and end with a bye reconnect cleanly, however many in a row"() {
    given: "an up to date client whose streams Edge evicts"
      config.isServerEvaluation() >> true
      retryer.fromValue("bye") >> SSEResultState.BYE
      def connection = resumedConnection()
    when:
      6.times {
        connection.opened()
        tracker.process(connection, reconnector, "bye", null, null)
        tracker.connectionLost(connection, 0, reconnector)
        connection = tracker.claim(true)
      }
    then:
      6 * retryer.edgeResult(EdgeConnectionState.SUCCESS, reconnector)
      6 * retryer.edgeResult(EdgeConnectionState.SERVER_SAID_BYE, reconnector)
      0 * retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, _)
    and: "the bye has no id, so the last event id is kept"
      connection.lastEventId == "1"
  }

  def "a stream that isn't resumed and sends nothing never worked, however long it stays open"() {
    given: "e.g. a proxy that accepts the connection and passes nothing through"
      config.isServerEvaluation() >> true
      def connection = tracker.claim(false)
      connection.opened()
    when:
      tracker.connectionLost(connection, 0, reconnector)
    then:
      0 * retryer.edgeResult(EdgeConnectionState.SUCCESS, _)
      1 * retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
  }

  def "after a context change a stream isn't resumed, so one that sends nothing never worked"() {
    given:
      config.isServerEvaluation() >> true
      resumedConnection()
      def connection = tracker.contextChange("plan=free,userkey=ling", new CompletableFuture<Readiness>()).connection
      connection.opened()
    when:
      tracker.connectionLost(connection, 0, reconnector)
    then:
      connection.lastEventId == null
      0 * retryer.edgeResult(EdgeConnectionState.SUCCESS, _)
      1 * retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
  }

  def "the reconnect for a lost connection is queued in the same step as it is released, so a context change can't cancel it before it exists"() {
    given: "a context change that tries to run while the lost connection's reconnect is being queued"
      config.isServerEvaluation() >> true
      def connection = tracker.contextChange("plan=free,userkey=ling", new CompletableFuture<Readiness>()).connection
      Thread changer = null
      def order = Collections.synchronizedList([])
      retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector) >> {
        changer = Thread.start { tracker.contextChange("plan=paid,userkey=ling", new CompletableFuture<Readiness>()) }
        changer.join(200) // can't complete while the reconnect is still being queued
        order.add("queued")
      }
      retryer.cancelReconnects() >> { order.add("cancelled") }
    when:
      tracker.connectionLost(connection, 0, reconnector)
      changer.join(5000)
    then: "the cancel comes after the reconnect it cancels"
      order == ["queued", "cancelled"]
  }

  def "a failure event from a connection a context change has replaced doesn't stop the retryer or mark us failed"() {
    given: "the old context's connection has started applying a failure event when the context changes"
      config.isServerEvaluation() >> true
      def old = tracker.contextChange("plan=free,userkey=ling", new CompletableFuture<Readiness>()).connection
      retryer.fromValue("failure") >> {
        tracker.contextChange("plan=paid,userkey=ling", new CompletableFuture<Readiness>())
        SSEResultState.FAILURE
      }
    when:
      tracker.process(old, reconnector, "failure", null, null)
    then:
      0 * retryer.edgeResult(_, _)
      0 * retryer.convertSSEState(_, _, _, _)
  }

  def "a features event with no data is ignored, so it doesn't release callers or become the id we resume from"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
    when:
      tracker.process(connection, reconnector, "features", "7", null)
      tracker.connectionLost(connection, 0, reconnector)
      def next = tracker.claim(true)
    then:
      0 * retryer.convertSSEState(_, _, _, _)
      0 * retryer.edgeResult(EdgeConnectionState.SUCCESS, _)
      next.lastEventId == null
  }

  def "a features event with no data doesn't release those waiting"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
    when:
      tracker.process(connection, reconnector, "features", "7", null)
    then:
      !waiting.done
  }

  def "a config event from a connection a context change has replaced doesn't reach the retryer"() {
    given: "the old context's connection has started applying a config event when the context changes"
      config.isServerEvaluation() >> true
      def old = tracker.contextChange("plan=free,userkey=ling", new CompletableFuture<Readiness>()).connection
      retryer.fromValue("config") >> {
        tracker.contextChange("plan=paid,userkey=ling", new CompletableFuture<Readiness>())
        SSEResultState.CONFIG
      }
    when:
      tracker.process(old, reconnector, "config", null, '{"edge.stale": true}')
    then:
      0 * retryer.edgeConfigInfo(_)
  }

  def "a config event with no data is ignored and doesn't release those waiting"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("config") >> SSEResultState.CONFIG
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
    when:
      tracker.process(connection, reconnector, "config", null, null)
    then:
      0 * retryer.edgeConfigInfo(_)
      !waiting.done
  }

  def "a bye before the features doesn't release those waiting for them"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("bye") >> SSEResultState.BYE
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
    when:
      tracker.process(connection, reconnector, "bye", null, null)
    then:
      !waiting.done
    when: "the connection then goes"
      tracker.connectionLost(connection, 0, reconnector)
    then: "a reconnect is coming, so they wait for its features (used_directly)"
      !waiting.done
  }

  def "once a connection is abandoned we never connect again"() {
    given:
      config.isServerEvaluation() >> true
      def connection = tracker.claim(false)
      tracker.abandon(connection)
    when:
      def later = tracker.claim(false)
      def change = new CompletableFuture<Readiness>()
      def todo = tracker.contextChange("plan=free,userkey=ling", change)
    then:
      later == null
      todo.connection == null
      change.done
  }

  def "a reconnect the retryer cancelled after it started doesn't claim a connection"() {
    given: "a lost connection, so a reconnect is pending"
      config.isServerEvaluation() >> true
      tracker.connectionLost(tracker.claim(false), 0, reconnector)
    when:
      def claimed = tracker.claim(true)
    then:
      1 * retryer.isReconnectCancelled() >> true
      claimed == null
  }

  def "an event with empty data is ignored like one with none"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
    when:
      tracker.process(connection, reconnector, "features", "7", "")
    then:
      0 * retryer.convertSSEState(_, _, _, _)
      !waiting.done
  }

  def "an event that fails to apply doesn't release those waiting for the context's features"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      retryer.convertSSEState(*_) >> { throw new RuntimeException("JSON failed") }
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
    when:
      tracker.process(connection, reconnector, "features", "7", "bad-data")
    then:
      !waiting.done
    when: "the connection then goes"
      tracker.connectionLost(connection, 0, reconnector)
    then: "a reconnect is coming, so they wait for its features (used_directly)"
      !waiting.done
  }

  def "if the retryer throws when told a connection is lost, those waiting are still released and we can connect again"() {
    given:
      config.isServerEvaluation() >> true
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
      retryer.edgeResult(_, _) >> { throw new java.util.concurrent.RejectedExecutionException("shut down") }
    when:
      def lost = tracker.connectionLost(connection, 0, reconnector)
    then:
      lost
      waiting.done
    and: "no reconnect is coming, so we don't wait for one"
      tracker.claim(false) != null
  }

  def "abandoning a connection closes the retryer, as nothing will reconnect"() {
    given:
      def connection = tracker.claim(false)
    when:
      tracker.abandon(connection)
    then:
      1 * retryer.close()
      tracker.closed
  }

  def "being told we can't have features doesn't make us resume from the failure's id"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("failure") >> SSEResultState.FAILURE
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
    when:
      tracker.process(connection, reconnector, "failure", "5", null)
      tracker.connectionLost(connection, 0, reconnector)
    then: "those waiting were released"
      waiting.done
    and: "a reconnect isn't resumed"
      tracker.claim(true).lastEventId == null
  }

  def "attempt-reset: an ack and a bye show the connection works, so it ends cleanly"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("ack") >> SSEResultState.ACK
      retryer.fromValue("bye") >> SSEResultState.BYE
      def connection = tracker.claim(false)
      connection.opened()
    when:
      tracker.process(connection, reconnector, "ack", null, '{"status":"discover"}')
      tracker.process(connection, reconnector, "bye", null, null)
      tracker.connectionLost(connection, 0, reconnector)
    then:
      1 * retryer.edgeResult(EdgeConnectionState.SUCCESS, reconnector)
      1 * retryer.edgeResult(EdgeConnectionState.SERVER_SAID_BYE, reconnector)
      0 * repository.notify(*_)
  }

  def "heartbeat: an ack whose data is a JSON string is ignored, and does not fail"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("ack") >> SSEResultState.ACK
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("userkey=ling", waiting).connection
    when:
      def keep = tracker.process(connection, reconnector, "ack", null, '"❤️"')
    then:
      keep
      0 * retryer.convertSSEState(*_)
      0 * repository.notify(*_)
      0 * repository.updateFeatures(*_)
      !waiting.done
  }

  def "short-connections: a connection that ends within the threshold is a failure, whatever it delivered"() {
    given:
      shortMs = 60_000
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      retryer.fromValue("bye") >> SSEResultState.BYE
      def connection = tracker.claim(false)
      connection.opened()
    when: "a cache replays a closed stream: the features, then a bye"
      tracker.process(connection, reconnector, "features", "1", "data")
      tracker.process(connection, reconnector, "bye", null, null)
      tracker.connectionLost(connection, 0, reconnector)
    then: "its events are still applied, but nothing resets the backoff"
      1 * retryer.convertSSEState(SSEResultState.FEATURES, "data", repository, _)
      0 * retryer.edgeResult(EdgeConnectionState.SUCCESS, _)
      0 * retryer.edgeResult(EdgeConnectionState.SERVER_SAID_BYE, _)
      1 * retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
  }

  def "short-connections: a reset earned within the threshold is made once the connection has lasted it"() {
    given:
      shortMs = 60_000
      config.isServerEvaluation() >> true
      retryer.fromValue("ack") >> SSEResultState.ACK
      retryer.fromValue("bye") >> SSEResultState.BYE
      def connection = tracker.claim(false)
      connection.opened()
    when: "an event arrives within the threshold"
      tracker.process(connection, reconnector, "ack", null, null)
    then:
      0 * retryer.edgeResult(*_)
    when: "the threshold passes and Edge says bye"
      shortMs = 0
      tracker.process(connection, reconnector, "bye", null, null)
      tracker.connectionLost(connection, 0, reconnector)
    then:
      1 * retryer.edgeResult(EdgeConnectionState.SUCCESS, reconnector)
    then:
      1 * retryer.edgeResult(EdgeConnectionState.SERVER_SAID_BYE, reconnector)
  }

  def "short-connections: a connection lost after the threshold makes the reset it earned before the failure"() {
    given:
      shortMs = 60_000
      config.isServerEvaluation() >> true
      retryer.fromValue("ack") >> SSEResultState.ACK
      def connection = tracker.claim(false)
      connection.opened()
      tracker.process(connection, reconnector, "ack", null, null)
    when:
      shortMs = 0
      tracker.connectionLost(connection, 0, reconnector)
    then:
      1 * retryer.edgeResult(EdgeConnectionState.SUCCESS, reconnector)
    then:
      1 * retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
  }

  def "edge-stale: a config with an edge.stale key, whatever its value, marks the environment stale and stops without failing"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("config") >> SSEResultState.CONFIG
      def stopped = false
      retryer.isStopped() >> { stopped }
      def connection = tracker.claim(false)
    when:
      def keep = tracker.process(connection, reconnector, "config", null, data)
      tracker.connectionLost(connection, 0, reconnector)
    then:
      !keep
      1 * retryer.edgeConfigInfo(data) >> { stopped = true }
      1 * repository.markEnvironmentStale()
      0 * repository.notify(*_)
      tracker.claim(true) == null
    where:
      data << ['{"edge.stale": true}', '{"edge.stale": false}', '{"edge.stale": null}']
  }

  def "a config without an edge.stale key, or that is not a JSON object, is ignored"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("config") >> SSEResultState.CONFIG
      def connection = tracker.claim(false)
    when:
      def keep = tracker.process(connection, reconnector, "config", null, data)
    then:
      keep
      0 * retryer.edgeConfigInfo(_)
      0 * repository.markEnvironmentStale()
    where:
      data << ['{"edge.fresh": true}', '"edge.stale"', '["edge.stale"]']
  }

  def "stopping-for-good: once features have arrived, a 4xx is still a failure (Stale, not Failed, in the repository)"() {
    given:
      config.isServerEvaluation() >> false
      def stopped = false
      retryer.isStopped() >> { stopped }
      repository.getReadiness() >> Readiness.Ready
      def connection = tracker.claim(false)
    when:
      tracker.connectionLost(connection, 401, reconnector)
    then:
      1 * retryer.edgeResult(EdgeConnectionState.API_KEY_NOT_FOUND, reconnector) >> { stopped = true }
      1 * repository.notify(SSEResultState.FAILURE, "streaming")
  }

  def "a new context's connection carries its contextSha, and no Last-Event-ID"() {
    given:
      config.isServerEvaluation() >> true
      resumedConnection()
    when:
      def connection = tracker.contextChange("userkey=orm", "sha-orm", new CompletableFuture<Readiness>()).connection
    then:
      connection.contextSha == "sha-orm"
      connection.lastEventId == null
  }

  def "an error applying an event has the client drop the connection, and those waiting wait for the reconnect"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      retryer.convertSSEState(*_) >> { throw new StackOverflowError() }
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
    when:
      def keep = tracker.process(connection, reconnector, "features", "1", "data")
    then:
      !keep
      !tracker.closed
    when: "the client reports it lost"
      tracker.connectionLost(connection, 0, reconnector)
    then: "it is retried, and those waiting wait for the reconnect's features"
      !waiting.done
      1 * retryer.edgeResult(EdgeConnectionState.CONNECTION_FAILURE, reconnector)
  }

  def "a library clash while applying an event gives up for good, as retrying won't fix it"() {
    given:
      config.isServerEvaluation() >> true
      retryer.fromValue("features") >> SSEResultState.FEATURES
      retryer.convertSSEState(*_) >> { throw new NoSuchMethodError("jackson") }
      repository.getReadiness() >> Readiness.NotReady
      def waiting = new CompletableFuture<Readiness>()
      def connection = tracker.contextChange("plan=free,userkey=ling", waiting).connection
    when:
      def keep = tracker.process(connection, reconnector, "features", "1", "data")
    then:
      !keep
      tracker.closed
      waiting.done
      1 * retryer.close()
      1 * repository.notify(SSEResultState.FAILURE, "streaming")
      0 * retryer.edgeResult(*_)
  }

  def "a #status is reported to the retryer as #state, however soon it came"() {
    given:
      shortMs = 10_000
      def connection = tracker.claim(false)
    when:
      tracker.connectionLost(connection, status, reconnector)
    then:
      1 * retryer.edgeResult(state, reconnector)
    where:
      status | state
      500    | EdgeConnectionState.SERVER_ERROR
      503    | EdgeConnectionState.SERVER_ERROR
      302    | EdgeConnectionState.SERVER_ERROR
      103    | EdgeConnectionState.SERVER_ERROR
      0      | EdgeConnectionState.CONNECTION_FAILURE
      200    | EdgeConnectionState.CONNECTION_FAILURE
      429    | EdgeConnectionState.API_KEY_NOT_FOUND
  }
}
