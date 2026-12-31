package io.featurehub.client

import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification

import java.util.concurrent.ExecutorService

/**
 * featurehub-protocol.yaml section 3, the repository: readiness and its transitions, what each notification does, the
 * update rule, and the connection events. Named after the conformance checks they cover.
 */
class RepositoryReadinessSpec extends Specification {
  ClientFeatureRepository repo
  List<Object> told
  UUID envId = UUID.randomUUID()

  def setup() {
    def exec = [
      execute: { Runnable cmd -> cmd.run() },
      shutdownNow: { -> },
      isShutdown: { false }
    ] as ExecutorService

    repo = new ClientFeatureRepository(exec)
    told = []
    repo.addReadinessListener({ told << it })
    repo.addConnectionEventListener({ told << it })
    told.clear() // the readiness listener is told the current state when it is added
  }

  FeatureState fs(String key, Object value, long version = 1) {
    return new FeatureState().id(UUID.nameUUIDFromBytes(key.bytes)).environmentId(envId).key(key).version(version)
      .type(value instanceof Boolean ? FeatureValueType.BOOLEAN : FeatureValueType.STRING).value(value)
  }

  def "readiness-broadcast: the first full set broadcasts Ready once, later ones that leave it Ready nothing"() {
    when:
      repo.updateFeatures([fs('ling', true)])
      repo.updateFeatures([fs('ling', true)])
      repo.updateFeatures([fs('ling', false, 2)])
    then:
      told == [Readiness.Ready]
      repo.readiness == Readiness.Ready
  }

  def "readiness-broadcast: a changed feature in a later full set still calls that feature's listeners"() {
    given:
      repo.updateFeatures([fs('orm', 'chago')])
      def values = []
      repo.getFeat('orm').addListener({ values << it.string } as FeatureListener)
    when:
      repo.updateFeatures([fs('orm', 'fiona', 2)])
    then:
      values == ['fiona']
  }

  def "context-change-readiness: a context change takes Ready to Stale and the new context's full set back to Ready"() {
    given:
      repo.updateFeatures([fs('kwong', true)])
    when:
      repo.contextChanging()
    then:
      repo.readiness == Readiness.Stale
      repo.getFeat('kwong').flag // the old features are still held and evaluated
    when:
      repo.updateFeatures([fs('kwong', false, 2)])
    then:
      repo.readiness == Readiness.Ready
      told == [Readiness.Ready, Readiness.Stale, Readiness.Ready]
  }

  def "a context change before any features leaves readiness NotReady"() {
    when:
      repo.contextChanging()
    then:
      repo.readiness == Readiness.NotReady
      told == []
  }

  def "permanent-failure: a failure before features is Failed, and final"() {
    when:
      repo.notify(SSEResultState.FAILURE, 'polling')
    then:
      repo.readiness == Readiness.Failed
      repo.connectionFailed
      told == [Readiness.Failed, ConnectionEvent.ConnectionFailed]
    when: "features arrive anyway (e.g. from a store)"
      repo.updateFeatures([fs('uni', true)])
    then: "they are applied, but Failed is final"
      repo.readiness == Readiness.Failed
      repo.getFeat('uni').flag
  }

  def "permanent-failure: a failure after features is Stale, and the features keep resolving"() {
    given:
      repo.updateFeatures([fs('tofu', 'char-siu')])
    when:
      repo.notify(SSEResultState.FAILURE, 'streaming')
    then:
      repo.readiness == Readiness.Stale
      repo.connectionFailed
      repo.getFeat('tofu').string == 'char-siu'
      told == [Readiness.Ready, Readiness.Stale, ConnectionEvent.ConnectionFailed]
  }

  def "readiness-transitions: after a failure a full set is applied but readiness stays Stale"() {
    given:
      repo.updateFeatures([fs('juad', 'fwend')])
      repo.notify(SSEResultState.FAILURE, 'streaming')
    when:
      repo.updateFeatures([fs('juad', 'abu chicken kwong', 2)])
    then:
      repo.readiness == Readiness.Stale
      repo.getFeat('juad').string == 'abu chicken kwong'
  }

  def "failure-after-context-change: readiness stays Stale (not Failed) and the old features still resolve"() {
    given:
      repo.updateFeatures([fs('isaan', true)])
      repo.contextChanging()
    when:
      repo.notify(SSEResultState.FAILURE, 'polling')
    then:
      repo.readiness == Readiness.Stale
      repo.connectionFailed
      repo.getFeat('isaan').flag
      // readiness was already Stale, so only the connection event tells anyone
      told == [Readiness.Ready, Readiness.Stale, ConnectionEvent.ConnectionFailed]
  }

  def "edge-stale: the environment going stale after features is Stale, told once"() {
    given:
      repo.updateFeatures([fs('khon kaen', true)])
    when:
      repo.markEnvironmentStale()
      repo.markEnvironmentStale()
    then:
      repo.readiness == Readiness.Stale
      repo.environmentStale
      !repo.connectionFailed
      told == [Readiness.Ready, Readiness.Stale, ConnectionEvent.EnvironmentStale]
  }

  def "a stale environment before any features leaves readiness NotReady"() {
    when:
      repo.markEnvironmentStale()
    then:
      repo.readiness == Readiness.NotReady
      told == [ConnectionEvent.EnvironmentStale]
  }

  def "connection-events: each is told once, however often it recurs"() {
    when:
      repo.notify(SSEResultState.FAILURE, 'streaming')
      repo.notify(SSEResultState.FAILURE, 'streaming')
    then:
      told.count { it == ConnectionEvent.ConnectionFailed } == 1
  }

  def "connection-events: a listener added after both is told them at once, failed before stale"() {
    given:
      repo.updateFeatures([fs('always wonder', true)])
      repo.markEnvironmentStale()
      repo.notify(SSEResultState.FAILURE, 'polling')
    when:
      def late = []
      repo.addConnectionEventListener({ late << it })
    then:
      late == [ConnectionEvent.ConnectionFailed, ConnectionEvent.EnvironmentStale]
  }

  def "connection-events: a listener that throws does not stop the others"() {
    given:
      def others = []
      repo.addConnectionEventListener({ throw new RuntimeException('keep silent') })
      repo.addConnectionEventListener({ others << it })
    when:
      repo.notify(SSEResultState.FAILURE, 'polling')
    then:
      others == [ConnectionEvent.ConnectionFailed]
  }

  def "bye-not-stale: a bye leaves readiness as it was and broadcasts nothing"() {
    given:
      repo.updateFeatures([fs('kornaphat', true)])
      told.clear()
    when:
      repo.notify(SSEResultState.BYE, 'streaming')
    then:
      repo.readiness == Readiness.Ready
      told == []
  }

  def "a full set removes the held features it no longer has, but keeps keys code only asked for"() {
    given:
      repo.updateFeatures([fs('sirilak', true), fs('omu&co', true)])
      repo.getFeat('ormkorn') // only asked for, there is no such feature
    when:
      repo.updateFeatures([fs('sirilak', true)])
    then:
      repo.getFeat('sirilak').exists()
      !repo.features.containsKey('omu&co')
      repo.features.containsKey('ormkorn')
  }

  def "an invalid feature in a full set is skipped and its key counts as not in the set"() {
    given:
      repo.updateFeatures([fs('sethratanapong', 'one')])
    when: "the feature arrives with no version"
      repo.updateFeatures([new FeatureState().id(UUID.randomUUID()).environmentId(envId).key('sethratanapong').type(FeatureValueType.STRING).value('two')])
    then:
      !repo.getFeat('sethratanapong').exists()
      repo.readiness == Readiness.Ready
  }

  def "features-invalid-payload: a null set changes nothing"() {
    given:
      repo.updateFeatures([fs('ling', true)])
    when:
      repo.updateFeatures(null, 'polling')
    then:
      repo.getFeat('ling').flag
      repo.readiness == Readiness.Ready
  }

  def "update rule: the same version with the same value, v, id and type is rejected"() {
    given:
      repo.updateFeatures([fs('orm', 'kornaphat')])
    expect:
      !repo.updateFeature(fs('orm', 'kornaphat'))
      !repo.updateFeature(fs('orm', 'new', 0)) // an older version
  }

  def "update rule: the same version with another v (a server evaluated context change) replaces it"() {
    given:
      repo.updateFeatures([fs('orm', 'kornaphat')])
    when:
      def changed = repo.updateFeature(fs('orm', 'kornaphat').v('strategy-1'))
    then:
      changed
      repo.getFeat('orm').feature.fs.v == 'strategy-1'
  }

  def "update rule: the same version with another id or type replaces it"() {
    given:
      repo.updateFeatures([fs('ling', 'lingling kwong')])
    expect:
      repo.updateFeature(fs('ling', 'lingling kwong').id(UUID.randomUUID()))
      repo.updateFeature(fs('ling', 'lingling kwong').id(UUID.randomUUID()).type(FeatureValueType.JSON))
  }

  def "readiness-transitions: clearing the features goes Ready, Stale, NotReady"() {
    given:
      repo.updateFeatures([fs('ling', true)])
    when:
      repo.close()
    then:
      told == [Readiness.Ready, Readiness.Stale, Readiness.NotReady]
  }

  def "readiness-transitions: closing while Ready is still being told ends with NotReady, after Ready"() {
    given: "a repository whose listeners are told on their own thread"
      def pool = java.util.concurrent.Executors.newFixedThreadPool(2)
      def threaded = new ClientFeatureRepository(pool)
      def heard = Collections.synchronizedList([])
      def telling = new java.util.concurrent.CountDownLatch(1)
      def release = new java.util.concurrent.CountDownLatch(1)
      threaded.addReadinessListener({ r ->
        if (r == Readiness.Ready) {
          telling.countDown()
          release.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        heard << r
      })
      // it is told NotReady only if that is still so when its turn comes, so the features wait for it
      def until = System.currentTimeMillis() + 5000
      while (heard.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(5)
    when: "the features arrive and the listener is still being told Ready when the repository closes"
      threaded.updateFeatures([fs('ling', true)])
      telling.await(5, java.util.concurrent.TimeUnit.SECONDS)
      def closing = java.util.concurrent.CompletableFuture.runAsync { threaded.close() }
      Thread.sleep(200)
      release.countDown()
      closing.get(5, java.util.concurrent.TimeUnit.SECONDS)
    then: "it hears Ready, then Stale and NotReady, all before close returned"
      heard == [Readiness.NotReady, Readiness.Ready, Readiness.Stale, Readiness.NotReady]
    cleanup:
      pool?.shutdownNow()
  }

  def "a listener that closes the repository is told of the close after what it is being told"() {
    given:
      def pool = java.util.concurrent.Executors.newFixedThreadPool(2)
      def threaded = new ClientFeatureRepository(pool)
      def heard = Collections.synchronizedList([])
      def done = new java.util.concurrent.CountDownLatch(1)
      threaded.addReadinessListener({ r ->
        heard << r
        if (r == Readiness.Ready) {
          threaded.close()
        }
        if (heard.size() == 4) {
          done.countDown()
        }
      })
      // it is told NotReady only if that is still so when its turn comes, so the features wait for it
      def until = System.currentTimeMillis() + 5000
      while (heard.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(5)
    when:
      threaded.updateFeatures([fs('ling', true)])
    then:
      done.await(5, java.util.concurrent.TimeUnit.SECONDS)
      heard == [Readiness.NotReady, Readiness.Ready, Readiness.Stale, Readiness.NotReady]
    cleanup:
      pool?.shutdownNow()
  }

  def "no_locks: close waits a second at most for a listener still being told something on another thread"() {
    given:
      def pool = java.util.concurrent.Executors.newFixedThreadPool(2)
      def threaded = new ClientFeatureRepository(pool)
      def telling = new java.util.concurrent.CountDownLatch(1)
      threaded.addReadinessListener({ r ->
        if (r == Readiness.Ready) {
          telling.countDown()
          Thread.sleep(3000)
        }
      })
      threaded.updateFeatures([fs('ling', true)])
      telling.await(5, java.util.concurrent.TimeUnit.SECONDS)
    when:
      def started = System.nanoTime()
      threaded.close()
      def tookMs = (System.nanoTime() - started) / 1_000_000
    then:
      tookMs <= 1100
    cleanup:
      pool?.shutdownNow()
  }
}
