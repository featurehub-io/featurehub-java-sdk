package io.featurehub.client

import io.featurehub.sse.model.FeatureState
import spock.lang.Specification

/**
 * featurehub-protocol.yaml encoding.sha test vectors: feature ids there aren't always UUIDs, so the sha256 of the
 * joined input is checked for those, and the sha of real features for the UUID one.
 */
class FeatureSetShaSpec extends Specification {
  def "encoding.sha: the joined input hashes to the spec's vectors"() {
    expect:
      FeatureSetSha.sha256(input) == sha
    where:
      input                                                                                                                               | sha
      ""                                                                                                                                  | "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
      "only:0"                                                                                                                            | "03a55f20ac287349c236160cf813e321e0084e7c2cdef7cabf43374a85a971a8"
      "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d:12|a0000000-0000-4000-8000-000000000000:1|f3c1a2b4-1d2e-4c5b-9a8b-7c6d5e4f3a2b:3" | "ffef4b48076b58be67b0abe8baa76b13915242208613701a2d3a8328e3eb4ef1"
  }

  def "encoding.sha: features are sorted by id, whatever order they come in"() {
    given:
      def features = [
        new FeatureState().id(UUID.fromString("f3c1a2b4-1d2e-4c5b-9a8b-7c6d5e4f3a2b")).key("kwong-pastry").version(3),
        new FeatureState().id(UUID.fromString("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d")).key("orm").version(12),
        new FeatureState().id(UUID.fromString("a0000000-0000-4000-8000-000000000000")).key("ling").version(1),
      ]
    expect:
      FeatureSetSha.sha(features) == "ffef4b48076b58be67b0abe8baa76b13915242208613701a2d3a8328e3eb4ef1"
      FeatureSetSha.sha(features.reverse()) == "ffef4b48076b58be67b0abe8baa76b13915242208613701a2d3a8328e3eb4ef1"
  }

  def "encoding.sha: no features is the hash of the empty string, and a missing version counts as 0"() {
    expect:
      FeatureSetSha.sha([]) == "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
      FeatureSetSha.sha([new FeatureState().id(UUID.fromString("a0000000-0000-4000-8000-000000000000"))]) ==
        FeatureSetSha.sha256("a0000000-0000-4000-8000-000000000000:0")
  }
}
