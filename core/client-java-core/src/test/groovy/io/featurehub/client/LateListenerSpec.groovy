package io.featurehub.client

import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService

/**
 * featurehub-protocol.yaml 1.28.5 transport.replaced_connection.nothing_from_the_old_one (conformance
 * replaced-connection): listeners are told from a queue, on the repository's executor, so one can be told after the
 * connection has been replaced of something applied before it. It is told only if that is still true then; otherwise
 * the event is dropped, as a late Ready or Stale would say what the repository is not.
 */
class LateListenerSpec extends Specification {
  List<Runnable> queued = new CopyOnWriteArrayList<>()
  ExecutorService held = [execute: { Runnable r -> queued << r }, isShutdown: { false }, shutdownNow: { -> [] }] as ExecutorService
  ClientFeatureRepository repo = new ClientFeatureRepository(held)
  List<Readiness> told = new CopyOnWriteArrayList<>()

  void runQueued() {
    while (!queued.isEmpty()) {
      queued.remove(0).run()
    }
  }

  static List<FeatureState> features(String value) {
    [new FeatureState().id(UUID.fromString('00000000-0000-4000-8000-00000000000d')).key('kwong-pastry').version(1)
       .type(FeatureValueType.STRING).value(value).l(false)]
  }

  def setup() {
    repo.addReadinessListener({ told << it })
    runQueued()
    told.clear()
  }

  def "the first connection's features make ling's repository Ready, and the new connection is rejected for good before the listener is told: it is told Stale only"() {
    when: "the features arrive, and before the listener is told the connection that replaced it is rejected for good"
      repo.updateFeatures(features('isaan'), 'first')
      repo.notify(SSEResultState.FAILURE, 'second')
      runQueued()
    then:
      repo.readiness == Readiness.Stale
      told == [Readiness.Stale]
  }

  def "an event told while it is still true is told as before"() {
    when:
      repo.updateFeatures(features('isaan'), 'first')
      runQueued()
      repo.notify(SSEResultState.FAILURE, 'second')
      runQueued()
    then:
      told == [Readiness.Ready, Readiness.Stale]
  }

  def "a listener that changes readiness when it is told Ready: the listener after it is not told the Ready that is no longer true"() {
    given: "ling's first listener, told Ready, marks the environment stale"
      List<Readiness> second = new CopyOnWriteArrayList<>()
      repo.addReadinessListener({ r -> if (r == Readiness.Ready) repo.markEnvironmentStale() })
      repo.addReadinessListener({ second << it })
      runQueued()
      second.clear()
    when:
      repo.updateFeatures(features('isaan'), 'first')
      runQueued()
    then:
      repo.readiness == Readiness.Stale
      told == [Readiness.Ready, Readiness.Stale]
      second == [Readiness.Stale]
  }

  def "closing with a Stale still to be told: a listener that last heard Ready hears Stale, then NotReady"() {
    given: "ling's features have arrived and the listener has been told Ready"
      repo.updateFeatures(features('isaan'), 'first')
      runQueued()
      assert told == [Readiness.Ready]
    when: "her plan changes, and the repository is closed before the listener is told Stale"
      repo.contextChanging()
      def closing = Thread.start { repo.close() }
      while (repo.readiness != Readiness.NotReady) { Thread.sleep(5) }
      // close() waits for the queue, so the queue is run here, after close() has added its own task
      while (closing.alive) { runQueued(); Thread.sleep(5) }
    then:
      told == [Readiness.Ready, Readiness.Stale, Readiness.NotReady]
  }
}
