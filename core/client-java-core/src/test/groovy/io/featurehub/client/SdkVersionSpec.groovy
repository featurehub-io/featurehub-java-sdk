package io.featurehub.client

import io.featurehub.client.utils.SdkVersion
import spock.lang.Specification

class SdkVersionSpec extends Specification {
  def "sdk version returns expected version"() {
    expect:
      SdkVersion.sdkVersion() == "3.7.5"
  }

  def "each client is named in its own header, whichever was asked for first"() {
    when:
      def ling = SdkVersion.sdkVersionHeader("Java-Ling")
      def orm = SdkVersion.sdkVersionHeader("Java-Orm")
    then:
      ling == "Java-Ling,${SdkVersion.sdkVersion()},${SdkVersion.SSE_API_VERSION}"
      orm == "Java-Orm,${SdkVersion.sdkVersion()},${SdkVersion.SSE_API_VERSION}"
      SdkVersion.sdkVersionHeader("Java-Ling") == ling
  }
}
