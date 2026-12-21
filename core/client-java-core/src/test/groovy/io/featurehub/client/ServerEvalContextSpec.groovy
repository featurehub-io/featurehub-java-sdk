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
      scc.userKey("fred").build().get()
      scc.clear().build().get()
    then: ""
      2 * repo.contextChanging()
      2 * edge.contextChanging(_, _)
      3 * edge.contextAttributes(_)
      _ * repo.isConnectionFailed() >> false
      _ * repo.isEnvironmentStale() >> false
      2 * edge.contextChange(null, '0') >> {
        def future = new CompletableFuture<>()
        future.complete(scc)
        return future
      }
      1 * edge.contextChange("userkey=fred", '6a1d1fa42d1c1917552a255a940792205cb62cc2efd6613ab5a3f75d0038518b') >> {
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
}
