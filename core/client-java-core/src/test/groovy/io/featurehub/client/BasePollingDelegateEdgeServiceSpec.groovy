package io.featurehub.client

import java.util.concurrent.atomic.AtomicInteger
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class BasePollingDelegateEdgeServiceSpec extends Specification {
  EdgeService inner
  InternalFeatureRepository repo
  ExecutorService executor
  BasePollingDelegateEdgeService service

  def setup() {
    inner = Mock(EdgeService)
    repo = Mock(InternalFeatureRepository)
    repo.applyForContext(*_) >> { a -> a[1].run(); true }
    executor = Executors.newSingleThreadExecutor()
    repo.getExecutor() >> executor
    repo.getReadiness() >> Readiness.Ready
    service = new BasePollingDelegateEdgeService(inner, repo) {}
  }

  def cleanup() {
    executor.shutdownNow()
  }

  // ---------------------------------------------------------------------------
  // poll()
  // ---------------------------------------------------------------------------

  def "poll() returns current readiness immediately when inner service is stopped"() {
    given:
      inner.isStopped() >> true
    when:
      def result = service.poll().get()
    then:
      result == Readiness.Ready
      0 * inner.poll()
  }

  def "poll() delegates to inner service and returns the result"() {
    given:
      inner.isStopped() >> false
    when:
      def result = service.poll().get()
    then:
      1 * inner.poll() >> CompletableFuture.completedFuture(Readiness.Ready)
      result == Readiness.Ready
  }

  def "poll() returns repo readiness when inner service poll throws"() {
    given:
      inner.isStopped() >> false
      inner.poll() >> { throw new RuntimeException("network error") }
    when:
      def result = service.poll().get()
    then:
      result == Readiness.Ready
  }

  def "a second poll() while busy is queued and completed when the first poll finishes"() {
    given:
      def pollStarted = new CountDownLatch(1)
      def releasePoll = new CountDownLatch(1)
      inner.isStopped() >> false
      inner.poll() >> {
        pollStarted.countDown()
        releasePoll.await()
        CompletableFuture.completedFuture(Readiness.Ready)
      }
    when:
      def future1 = service.poll()
      pollStarted.await(5, TimeUnit.SECONDS)  // wait until first poll is in progress
      def future2 = service.poll()            // busy=true → queued in waitingClients
      releasePoll.countDown()                 // unblock first poll
    then:
      future1.get(5, TimeUnit.SECONDS) == Readiness.Ready
      future2.get(5, TimeUnit.SECONDS) == Readiness.Ready
  }

  def "postPollActivity() resets the busy flag so a subsequent poll proceeds normally"() {
    given:
      inner.isStopped() >> false
      inner.poll() >> CompletableFuture.completedFuture(Readiness.Ready)
    when:
      service.poll().get()
      def result = service.poll().get(5, TimeUnit.SECONDS)
    then:
      result == Readiness.Ready
  }

  // ---------------------------------------------------------------------------
  // contextChange()
  // ---------------------------------------------------------------------------

  def "contextChange() returns current readiness immediately when inner is stopped"() {
    given:
      inner.isStopped() >> true
    when:
      def result = service.contextChange('header', 'sha').get()
    then:
      result == Readiness.Ready
      0 * inner.contextChange(_, _)
  }

  def "contextChange() returns current readiness immediately when needsContextChange is false"() {
    given:
      inner.isStopped() >> false
      inner.needsContextChange('header', 'sha') >> false
    when:
      def result = service.contextChange('header', 'sha').get()
    then:
      result == Readiness.Ready
      0 * inner.contextChange(_, _)
  }

  def "contextChange() delegates to inner service and returns the result"() {
    given:
      inner.isStopped() >> false
      inner.needsContextChange('header', 'sha') >> true
    when:
      def result = service.contextChange('header', 'sha').get()
    then:
      1 * inner.contextChange('header', 'sha') >> CompletableFuture.completedFuture(Readiness.Ready)
      result == Readiness.Ready
  }

  def "contextChange() returns repo readiness when inner contextChange throws"() {
    given:
      inner.isStopped() >> false
      inner.needsContextChange(_, _) >> true
      inner.contextChange(_, _) >> { throw new RuntimeException("network error") }
    when:
      def result = service.contextChange('header', 'sha').get()
    then:
      result == Readiness.Ready
  }

  // ---------------------------------------------------------------------------
  // Pure delegates
  // ---------------------------------------------------------------------------

  def "isClientEvaluation() delegates to inner service"() {
    when:
      def result = service.isClientEvaluation()
    then:
      1 * inner.isClientEvaluation() >> true
      result == true
  }

  def "isStopped() delegates to inner service"() {
    when:
      def result = service.isStopped()
    then:
      1 * inner.isStopped() >> false
      result == false
  }

  def "close() delegates to inner whether or not it has stopped, so it always releases its resources"() {
    given:
      inner.isStopped() >> stopped
    when:
      service.close()
    then:
      1 * inner.close()
    where:
      stopped << [false, true]
  }

  def "getConfig() delegates to inner service"() {
    given:
      def config = Mock(FeatureHubConfig)
    when:
      def result = service.getConfig()
    then:
      1 * inner.getConfig() >> config
      result == config
  }

  def "currentInterval() delegates to inner service"() {
    when:
      def result = service.currentInterval()
    then:
      1 * inner.currentInterval() >> 30L
      result == 30L
  }

  // ---------------------------------------------------------------------------
  // one request at a time (featurehub-protocol.yaml polling_transport.serialisation)
  // ---------------------------------------------------------------------------

  private static class Requests {
    final List<String> made = Collections.synchronizedList([])
    final AtomicInteger inFlight = new AtomicInteger()
    final AtomicInteger most = new AtomicInteger()
    final CountDownLatch firstStarted = new CountDownLatch(1)
    final CountDownLatch release = new CountDownLatch(1)

    CompletableFuture<Readiness> make(String what) {
      made << what
      most.accumulateAndGet(inFlight.incrementAndGet(), Math.&max)
      firstStarted.countDown()
      release.await(5, TimeUnit.SECONDS)
      inFlight.decrementAndGet()
      return CompletableFuture.completedFuture(Readiness.Ready)
    }
  }

  private Requests recorded() {
    final requests = new Requests()
    inner.isStopped() >> false
    inner.poll() >> { requests.make('poll') }
    inner.contextChange(_, _) >> { String header, String sha -> requests.make(header) }
    return requests
  }

  def "a context change waits for the poll in flight, and is then requested"() {
    given:
      def requests = recorded()
      def told = Collections.synchronizedList([])
      inner.needsContextChange(_, _) >> true
      inner.contextChanging(_, _) >> { String header, String sha -> told << header }
    when:
      def poll = service.poll()
      requests.firstStarted.await(5, TimeUnit.SECONDS)
      def change = service.contextChange('userkey=ling', 'sha-ling')
    then: "the client is told at once, so it ignores the answer to the poll"
      told == ['userkey=ling']
      requests.made == ['poll']
      !change.done
    when:
      requests.release.countDown()
      poll.get(5, TimeUnit.SECONDS)
      change.get(5, TimeUnit.SECONDS)
    then:
      requests.made == ['poll', 'userkey=ling']
      requests.most.get() == 1
  }

  def "serialisation: a context change that waited for a poll which asked with the new context makes no second request"() {
    given: "the poll in flight was made just after the context changed, so it carries ling's paid plan"
      def requests = recorded()
      def askedForPaid = false
      inner.needsContextChange(_, _) >> { !askedForPaid }
    when:
      def poll = service.poll()
      requests.firstStarted.await(5, TimeUnit.SECONDS)
      def change = service.contextChange('plan=paid,userkey=ling', 'sha-paid')
      askedForPaid = true
      requests.release.countDown()
      poll.get(5, TimeUnit.SECONDS)
      change.get(5, TimeUnit.SECONDS)
    then: "one request, and the change still waited for it"
      requests.made == ['poll']
  }

  def "only the last of several context changes made during a poll is requested, and all of them wait for it"() {
    given:
      def requests = recorded()
      inner.needsContextChange(_, _) >> true
    when:
      service.poll()
      requests.firstStarted.await(5, TimeUnit.SECONDS)
      def changes = ['free', 'paid', 'family'].collect { service.contextChange("plan=$it,userkey=ling", "sha-$it") }
      requests.release.countDown()
      changes*.get(5, TimeUnit.SECONDS)
    then:
      requests.made == ['poll', 'plan=family,userkey=ling']
      requests.most.get() == 1
  }

  def "a context change is requested even when everyone waiting for it holds every other thread"() {
    given: "one thread, and a task on it that waits, as ServerEvalFeatureContext.build() has"
      def requests = recorded()
      inner.needsContextChange(_, _) >> true
    when:
      service.poll()
      requests.firstStarted.await(5, TimeUnit.SECONDS)
      def change = service.contextChange('plan=free,userkey=ling', 'sha-free')
      def waiter = executor.submit({ change.get(5, TimeUnit.SECONDS) } as java.util.concurrent.Callable)
      requests.release.countDown()
    then:
      waiter.get(5, TimeUnit.SECONDS) == Readiness.Ready
  }

  def "a context change is not requested if the answer in flight stopped polling, and nobody is left waiting"() {
    given:
      def started = new CountDownLatch(1)
      def release = new CountDownLatch(1)
      def stopped = false
      inner.isStopped() >> { stopped }
      inner.needsContextChange(_, _) >> true
      inner.poll() >> {
        started.countDown()
        release.await(5, TimeUnit.SECONDS)
        stopped = true
        CompletableFuture.completedFuture(Readiness.Ready)
      }
    when:
      service.poll()
      started.await(5, TimeUnit.SECONDS)
      def change = service.contextChange('plan=free,userkey=ling', 'sha-free')
      release.countDown()
      change.get(5, TimeUnit.SECONDS)
    then:
      0 * inner.contextChange(_, _)
  }

  def "going back to the context already held withdraws the change that was waiting"() {
    given:
      def requests = recorded()
      inner.needsContextChange('plan=free,userkey=ling', _) >> false
      inner.needsContextChange('plan=paid,userkey=ling', _) >> true
    when:
      def poll = service.poll()
      requests.firstStarted.await(5, TimeUnit.SECONDS)
      def change = service.contextChange('plan=paid,userkey=ling', 'sha-paid')
      service.contextChange('plan=free,userkey=ling', 'sha-free')
      requests.release.countDown()
      poll.get(5, TimeUnit.SECONDS)
      change.get(5, TimeUnit.SECONDS)
    then:
      requests.made == ['poll']
  }

  def "contextChanging is passed to the client, so it ignores an answer for the old context"() {
    when:
      service.contextChanging('userkey=chago', 'sha-chago')
    then:
      1 * inner.contextChanging('userkey=chago', 'sha-chago')
  }

  // featurehub-protocol.yaml polling_transport.context_changed.same_context (conformance same-context-asked-again)
  def "after a failed request for a server evaluated context, asking for it again makes a request, and nothing else does (#mode)"() {
    given:
      def edge = Mock(EdgeService)
      def repository = Mock(InternalFeatureRepository)
      repository.applyForContext(*_) >> { a -> a[1].run(); true }
      def requests = new AtomicInteger()
      repository.getExecutor() >> executor
      repository.getReadiness() >> Readiness.Stale // the request failed: the context's features never arrived
      edge.isStopped() >> false
      edge.isClientEvaluation() >> false
      edge.needsContextChange(_, _) >>> [true, false, false]
      edge.contextChange(_, _) >> { requests.incrementAndGet(); CompletableFuture.completedFuture(Readiness.Stale) }
      def delegate = mode == 'passive' ? new PassivePollingDelegateEdgeService(edge, repository) :
        new BasePollingDelegateEdgeService(edge, repository) {}
    when:
      delegate.contextChange('userkey=ling', 'sha-ling').get(5, TimeUnit.SECONDS)
      Thread.sleep(100)
    then:
      requests.get() == 1
    when: "the application asks for it again"
      delegate.contextChange('userkey=ling', 'sha-ling').get(5, TimeUnit.SECONDS)
      Thread.sleep(100)
    then:
      requests.get() == 2
    where:
      mode << ['active', 'passive']
  }

  // transport.one_connection, for polling: a fake transport that, like the real ones, knows the context it was last given
  private EdgeService fakeEdge(AtomicInteger requests, CountDownLatch release, Readiness answer) {
    def current = [sha: null]
    return [
      isStopped: { -> false },
      isClientEvaluation: { -> false },
      needsContextChange: { String header, String sha -> sha != current.sha },
      contextChanging: { String header, String sha -> },
      contextChange: { String header, String sha ->
        current.sha = sha
        requests.incrementAndGet()
        release.await(5, TimeUnit.SECONDS)
        CompletableFuture.completedFuture(answer)
      },
      poll: { -> CompletableFuture.completedFuture(answer) },
    ] as EdgeService
  }

  def "one_connection: asking for a context whose request has just finished makes no second request"() {
    given:
      def requests = new AtomicInteger()
      def repository = Mock(InternalFeatureRepository)
      repository.applyForContext(*_) >> { a -> a[1].run(); true }
      repository.getExecutor() >> executor
      repository.getReadiness() >> Readiness.Ready
      def delegate = new BasePollingDelegateEdgeService(fakeEdge(requests, new CountDownLatch(0), Readiness.Ready), repository) {}
    when:
      delegate.contextChange('userkey=ling', 'sha-ling').get(5, TimeUnit.SECONDS)
      def again = delegate.contextChange('userkey=ling', 'sha-ling').get(5, TimeUnit.SECONDS)
      Thread.sleep(100)
    then:
      requests.get() == 1
      again == Readiness.Ready
  }

  def "one_connection: 20 callers for one context whose request fails make one request, and all get its failure"() {
    given:
      def requests = new AtomicInteger()
      def release = new CountDownLatch(1)
      def repository = Mock(InternalFeatureRepository)
      repository.applyForContext(*_) >> { a -> a[1].run(); true }
      def pool = Executors.newFixedThreadPool(21)
      repository.getExecutor() >> pool
      repository.getReadiness() >> Readiness.Stale // the request failed: the context's features never arrived
      def delegate = new BasePollingDelegateEdgeService(fakeEdge(requests, release, Readiness.Stale), repository) {}
      def gate = new CountDownLatch(1)
      def callers = Executors.newFixedThreadPool(20)
    when:
      def asked = (1..20).collect {
        callers.submit({ gate.await(); delegate.contextChange('userkey=orm', 'sha-orm').get(5, TimeUnit.SECONDS) } as java.util.concurrent.Callable)
      }
      gate.countDown()
      Thread.sleep(200) // every caller has asked while the request is in flight
      release.countDown()
      def answers = asked*.get(5, TimeUnit.SECONDS)
    then:
      requests.get() == 1
      answers.every { it == Readiness.Stale }
    cleanup:
      callers.shutdownNow()
      pool.shutdownNow()
  }

  def "a client evaluated context asked for again after a failed request makes no request: it is never sent"() {
    given:
      def edge = Mock(EdgeService)
      def repository = Mock(InternalFeatureRepository)
      repository.applyForContext(*_) >> { a -> a[1].run(); true }
      repository.getExecutor() >> executor
      repository.getReadiness() >> Readiness.NotReady
      edge.isStopped() >> false
      edge.isClientEvaluation() >> true
      edge.needsContextChange(_, _) >> false
      def delegate = new BasePollingDelegateEdgeService(edge, repository) {}
    when:
      delegate.contextChange(null, '0').get(5, TimeUnit.SECONDS)
    then:
      0 * edge.contextChange(_, _)
  }

  def "context_of_features: a #queued still waiting for a thread when the plan changes is never sent, only the change is"() {
    given: "the pool's only thread is busy"
      def requests = recorded()
      def busy = new CountDownLatch(1)
      requests.release.countDown()
      inner.needsContextChange(_, _) >> true
      executor.submit({ busy.await(5, TimeUnit.SECONDS) } as Runnable)
    when:
      def first = queued == 'poll' ? service.poll() : service.contextChange('plan=free,userkey=ling', 'sha-free')
      def paid = service.contextChange('plan=paid,userkey=ling', 'sha-paid')
      busy.countDown()
      first.get(5, TimeUnit.SECONDS)
      paid.get(5, TimeUnit.SECONDS)
    then:
      requests.made == ['plan=paid,userkey=ling']
    where:
      queued << ['context', 'poll']
  }

}
