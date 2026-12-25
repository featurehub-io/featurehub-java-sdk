package io.featurehub.client.jersey

import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureStateUpdate
import spock.lang.Specification

class PackagingSpec extends Specification {
  // a copy of them in this jar replaces the core's when it is first on the classpath, and may not be the same version
  def "the feature models come from java-client-api, not from this client's own jar"() {
    given:
      def own = RestClient.protectionDomain.codeSource.location
    expect:
      model.protectionDomain.codeSource.location != own
    where:
      model << [FeatureState, FeatureStateUpdate]
  }
}
