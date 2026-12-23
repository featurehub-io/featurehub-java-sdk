package io.featurehub.client

import io.featurehub.client.edge.EdgeRequest
import io.featurehub.client.snapshot.SnapshotPolling
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

/**
 * featurehub-protocol.yaml conformance request-urls.fixture: every entry of featurehub-sdk-docs
 * specs/fixtures/request_urls.json (copied unchanged into src/test/resources), as this SDK builds the URLs. The
 * clients' EdgeUrlsSpec checks the entries with a host query or a context on a real server, as sent.
 */
class RequestUrlsFixtureSpec extends Specification {
  @Shared Map fixture = new com.fasterxml.jackson.databind.ObjectMapper()
    .readValue(RequestUrlsFixtureSpec.getResourceAsStream('/request_urls.json'), Map)

  static String contextSha(List<String> apiKeys, Map<String, List<String>> context) {
    if (FeatureHubConfig.sdkKeyIsClientSideEvaluated(apiKeys)) {
      return '0'
    }

    FeatureStateUtils.contextSha(FeatureStateUtils.generateXFeatureHubHeaderFromMap(context))
  }

  @Unroll
  def "request-urls.fixture, edge: #entry.name"() {
    given:
      def config = new EdgeFeatureHubConfig(entry.host, entry.api_keys)
      def sha = contextSha(entry.api_keys, entry.context)
    expect: "the context's header, where the key sends it"
      FeatureHubConfig.sdkKeyIsClientSideEvaluated(entry.api_keys) ||
        FeatureStateUtils.generateXFeatureHubHeaderFromMap(entry.context) == entry.x_featurehub
    and:
      EdgeRequest.pollingUrl(config, sha) == entry.poll
      entry.stream == null || EdgeRequest.streamingUrl(config, sha) == entry.stream
      entry.update == null || EdgeRequest.featureUpdateUrl(config, entry.api_keys[0], entry.feature_key) == entry.update
    where:
      entry << fixture.edge
  }

  @Unroll
  def "request-urls.fixture, snapshot: #entry.name"() {
    expect:
      SnapshotPolling.url(entry.url, entry.context) == entry.request
    where:
      entry << fixture.snapshot
  }
}
