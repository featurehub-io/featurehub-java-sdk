package io.featurehub.client

import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * A client evaluated context has nothing to fetch (featurehub-protocol.yaml providers.context_change.when_local):
 * build() only makes sure the connection has started, and never holds a thread of the repository's pool waiting for
 * a request that needs one (review of PR 58: several first contexts built at once while polling hung for good).
 */
class ClientEvalConcurrentBuildSpec extends Specification {
  /** The polling client underneath: each request takes a little while, as one to FeatureHub does. */
  static class SlowPoll implements EdgeService {
    final AtomicInteger requests = new AtomicInteger()

    private Future<Readiness> request() {
      requests.incrementAndGet()
      Thread.sleep(200)
      return CompletableFuture.completedFuture(Readiness.Ready)
    }

    @Override Future<Readiness> contextChange(String newHeader, String contextSha) { request() }
    @Override Future<Readiness> poll() { request() }
    // as the polling clients do: the first context has not been asked for yet
    @Override boolean needsContextChange(String newHeader, String contextSha) { requests.get() == 0 }
    @Override boolean isClientEvaluation() { true }
    @Override boolean isStopped() { false }
    @Override void close() {}
    @Override FeatureHubConfig getConfig() { null }
    @Override long currentInterval() { 60 }
  }

  def "#builders first contexts built at once while polling all complete, and the poll is made"() {
    given: "the repository's real pool of three threads, and active polling"
      def repo = new ClientFeatureRepository(3)
      def poll = new SlowPoll()
      def edge = new ActivePollingDelegateEdgeService(poll, repo)
      def start = new CountDownLatch(1)
      def hung = new AtomicInteger()
      def users = ['ling', 'orm', 'kwong', 'kornaphat', 'sirilak', 'fiona', 'uni', 'tofu']
    when: "each request of a web server builds its own user's context as it starts"
      def threads = (0..<builders).collect { i ->
        Thread.start {
          start.await()
          try {
            new ClientEvalFeatureContext(null, repo, edge).userKey(users[i % users.size()]).build().get(5, TimeUnit.SECONDS)
          } catch (TimeoutException ignored) {
            hung.incrementAndGet()
          }
        }
      }
      start.countDown()
      threads*.join()
    then:
      hung.get() == 0
      poll.requests.get() >= 1
    cleanup:
      edge.close()
      repo.close()
    where:
      builders << [3, 6, 8]
  }
}
