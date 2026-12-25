package io.featurehub.client.utils;

import java.io.IOException;
import java.net.URL;
import java.util.Enumeration;
import java.util.jar.Manifest;

public class SdkVersion {
  private static final String VERSION = "FeatureHub-SDK-Version";
  // the same for every client in the JVM, unlike the client's name
  private static volatile String version = null;

  public static String SSE_API_VERSION = "1.1.3";

  public static String sdkVersionHeader(String variant) {
    return variant + "," + sdkVersion() + "," + SSE_API_VERSION;
  }

  public static String sdkVersion() {
    if (version != null) {
      return version;
    }

    try {
      final Enumeration<URL> resources = SdkVersion.class.getClassLoader().getResources("META-INF/MANIFEST.MF");

      while (resources.hasMoreElements() && version == null) {
        try {
          final Manifest manifest = new Manifest(resources.nextElement().openStream());
          String val = manifest.getMainAttributes().getValue(VERSION);
          if (val != null) {
            version = val;
            return val;
          }
        } catch (Exception ignored) {}
      }
    } catch (IOException ignored) {
    }

    // remembered too, as this is asked for on every request
    version = "<UNKNOWN>";
    return version;
  }
}
