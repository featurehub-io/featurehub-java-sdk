package io.featurehub.client

import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.SSEResultState
import io.featurehub.sse.model.StrategyAttributeCountryName
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * featurehub-protocol.yaml transport.context_of_features (conformance transport-late-features): a transport the
 * application writes itself, sent the one user's context, notifies through a receiver for the context its request was
 * for, and what it brings once that user's context has changed is ignored.
 */
class TransportLateFeaturesSpec extends Specification {
  static final UUID id = UUID.fromString('00000000-0000-4000-8000-00000000000b')

  /** An application's own transport: one receiver for each context it is asked for. */
  static class OwnTransport implements EdgeService {
    final InternalFeatureRepository repository
    final List<FeatureReceiver> receivers = new CopyOnWriteArrayList<>()
    volatile FeatureReceiver latest

    OwnTransport(InternalFeatureRepository repository) { this.repository = repository }

    @Override
    Future<Readiness> contextChange(String newHeader, String contextSha) {
      latest = repository.receiverFor(newHeader)
      receivers << latest
      return CompletableFuture.completedFuture(repository.readiness)
    }

    @Override boolean isClientEvaluation() { false }
    @Override boolean isStopped() { false }
    @Override void close() {}
    @Override FeatureHubConfig getConfig() { null }
    @Override Future<Readiness> poll() { CompletableFuture.completedFuture(repository.readiness) }
    @Override long currentInterval() { 0 }
  }

  static ExecutorService direct() {
    [execute: { Runnable r -> r.run() }, isShutdown: { false }, shutdownNow: { -> [] }] as ExecutorService
  }

  static List<FeatureState> features(String value) {
    [new FeatureState().id(id).key('kwong-pastry').version(1).type(FeatureValueType.STRING).value(value).l(false)]
  }

  def "features, a failure and a stale for the user's old context change nothing, and the new context's are applied"() {
    given: "one user, whose own country changes"
      def repo = new ClientFeatureRepository(direct())
      def transport = new OwnTransport(repo)
      def ling = new ServerEvalFeatureContext(repo, transport)
      ling.userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
      def inThailand = transport.latest
      ling.country(StrategyAttributeCountryName.NEW_ZEALAND).build().get()
      def inNewZealand = transport.latest
    expect:
      inThailand.contextHeader != inNewZealand.contextHeader
      !inThailand.current
      inNewZealand.current
    when: "the old context's answers arrive late"
      def applied = [inThailand.updateFeatures(features('isaan'), 'own'),
                     inThailand.updateFeature(features('isaan')[0], 'own'),
                     inThailand.notify(SSEResultState.FAILURE, 'own'),
                     inThailand.markEnvironmentStale()]
    then:
      applied == [false, false, false, false]
      !repo.getFeat('kwong-pastry').exists()
      repo.readiness != Readiness.Failed
      !repo.connectionFailed
      !repo.environmentStale
    when:
      def mine = inNewZealand.updateFeatures(features('omu&co'), 'own')
    then:
      mine
      repo.getFeat('kwong-pastry').string == 'omu&co'
      repo.readiness == Readiness.Ready
  }

  def "a delete for the old context is ignored too"() {
    given:
      def repo = new ClientFeatureRepository(direct())
      def transport = new OwnTransport(repo)
      def ling = new ServerEvalFeatureContext(repo, transport)
      ling.userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
      def inThailand = transport.latest
      inThailand.updateFeatures(features('isaan'), 'own')
      ling.country(StrategyAttributeCountryName.NEW_ZEALAND).build().get()
    when:
      def applied = inThailand.deleteFeature(new FeatureState().id(id).key('kwong-pastry'), 'own')
    then:
      !applied
      repo.getFeat('kwong-pastry').string == 'isaan'
  }

  def "a repository notified directly counts it as for the current context, as transports already written do"() {
    given:
      def repo = new ClientFeatureRepository(direct())
      def ling = new ServerEvalFeatureContext(repo, new OwnTransport(repo))
      ling.userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
    when:
      repo.updateFeatures(features('chago'), 'own')
    then:
      repo.getFeat('kwong-pastry').string == 'chago'
  }

  def "with late notifications given while the user's context changes 1000 times, none is applied as the new context's"() {
    given: "the value of each notification is the context it was fetched for"
      def violations = new AtomicInteger()
      def applied = new AtomicInteger()
      def repo = new ClientFeatureRepository(direct()) {
        @Override
        void updateFeatures(List<FeatureState> states, boolean force, String source) {
          applied.incrementAndGet()
          if (states[0].value != currentContextHeader()) {
            violations.incrementAndGet()
          }
          super.updateFeatures(states, force, source)
        }
      }
      def transport = new OwnTransport(repo)
      def ling = new ServerEvalFeatureContext(repo, transport)
      ling.userKey('ling').build().get()
      def done = new AtomicBoolean()
      def late = Thread.start {
        while (!done.get()) {
          def receiver = transport.latest
          receiver.updateFeatures(features(receiver.contextHeader), 'own')
        }
      }
    when: "the one user's own visit count changes"
      (1..1000).each { ling.attr('visits', it.toString()).build().get() }
      done.set(true)
      late.join()
    then:
      applied.get() > 0
      violations.get() == 0
  }
}
