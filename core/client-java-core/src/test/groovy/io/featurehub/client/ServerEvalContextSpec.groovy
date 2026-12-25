package io.featurehub.client

import spock.lang.Specification

import java.util.concurrent.CompletableFuture

class ServerEvalContextSpec extends Specification {
  FeatureHubConfig config
  InternalFeatureRepository repo
  EdgeService edge

  def setup() {
    config = Mock(FeatureHubConfig)
    repo = Mock(InternalFeatureRepository)
    edge = Mock(EdgeService)
  }

  def "a server eval context should allow a build which should trigger a poll"() {
    given: "i have the requisite setup"
      def scc = new ServerEvalFeatureContext(repo, edge)
    when: "i attempt to build"
      scc.build().get();
      // one anonymous user, whose own plan changes (signing in or out would be refused: one_user_enforced)
      scc.attr('plan', 'paid').build().get()
      scc.clear().build().get()
    then: ""
      2 * repo.contextChanging()
      // recorded before the edge is told, so an answer for the old context is ignored (transport.context_of_features)
      1 * repo.currentContext('plan=paid')
      1 * repo.currentContext(null)
      2 * edge.contextChanging(_, _)
      3 * edge.contextAttributes(_)
      _ * repo.isConnectionFailed() >> false
      _ * repo.isEnvironmentStale() >> false
      2 * edge.contextChange(null, '0') >> {
        def future = new CompletableFuture<>()
        future.complete(scc)
        return future
      }
      1 * edge.contextChange('plan=paid', FeatureStateUtils.contextSha('plan=paid')) >> {
        return CompletableFuture.completedFuture(scc)
      }
      3 * repo.execute { Runnable cmd -> cmd.run() }
      _ * repo.getExecutor() >> null
      0 * _
  }

  def "the connection is told of a new context before readiness goes Stale, so an old answer can't make it Ready"() {
    given:
      def scc = new ServerEvalFeatureContext(repo, edge)
      repo.isConnectionFailed() >> false
      repo.isEnvironmentStale() >> false
      repo.getExecutor() >> null
      repo.execute(_) >> { Runnable cmd -> cmd.run() }
    when:
      scc.userKey('kornaphat').build().get()
    then:
      1 * edge.contextAttributes([userkey: ['kornaphat']])
    then:
      1 * edge.contextChanging('userkey=kornaphat', _)
    then:
      1 * repo.contextChanging()
    then:
      1 * edge.contextChange('userkey=kornaphat', _) >> CompletableFuture.completedFuture(scc)
  }

  def "direct-context-change-limit: build() waits for the context's features no longer than its limit, whatever the transport"() {
    given: "a transport whose features never come"
      def pool = java.util.concurrent.Executors.newSingleThreadExecutor()
      repo.getExecutor() >> pool
      repo.execute(_) >> { Runnable cmd -> pool.execute(cmd) }
      edge.contextChange(_, _) >> new CompletableFuture<Readiness>()
      def scc = new ServerEvalFeatureContext(repo, edge) {
        @Override
        protected long contextChangeLimitMs() { 300 }
      }
    when:
      def start = System.currentTimeMillis()
      def built = scc.userKey('sirilak').build().get(3, java.util.concurrent.TimeUnit.SECONDS)
    then:
      built == scc
      System.currentTimeMillis() - start < 2000
    cleanup:
      pool.shutdownNow()
  }

  def "direct-context-change-limit: closing the config ends a build() that is waiting, which finishes as usual"() {
    given:
      def pool = java.util.concurrent.Executors.newSingleThreadExecutor()
      repo.getExecutor() >> pool
      repo.execute(_) >> { Runnable cmd -> pool.execute(cmd) }
      edge.contextChange(_, _) >> new CompletableFuture<Readiness>()
      def scc = new ServerEvalFeatureContext(repo, edge)
      def building = scc.userKey('sirilak').build()
      Thread.sleep(100)
    when: "the config is closed, which stops its repository's threads"
      pool.shutdownNow()
    then:
      building.get(2, java.util.concurrent.TimeUnit.SECONDS) == scc
  }
}
