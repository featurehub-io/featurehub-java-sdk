package io.featurehub.client.utils;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.regex.Pattern;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * What the SDK may log, or put in an error or event message, about a URL, an error or a feature
 * (featurehub-protocol.yaml featurehub_edge.request_url.in_logs). A URL's query can hold the user's context and the
 * application's tokens, its user and password are secret, and a streaming or update URL has the API key in its path.
 * Another library's error (an HTTP client's, a URL parser's, a JSON decoder's) often quotes the URL or the body it was
 * given, and cuts it short, so its text is never logged: only what kind of error it is. And as a damaged answer can
 * have a URL in any of a feature's fields, a key is only logged if it could be one, and a version only if it is a
 * number.
 *
 * <p>An error thrown by the application's own code (a listener, say) may be logged as it is.</p>
 */
public final class SafeLog {
  private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.-]+");
  private static final Pattern VERSION = Pattern.compile("-?[0-9]+");
  private static final Pattern PORT = Pattern.compile("[0-9]*");
  private static final String FEATURES = "/features";

  private SafeLog() {
  }

  /**
   * @return the URL's scheme, host and port, and its path up to /features (after which streaming and the updater have
   * the API key): never its user and password, query or fragment. A port that is not a number is left out, as with no
   * host name a password is read as the port (http://user:password/path). A path with an @ is left out, as a password
   * with a slash in it ends up there, and a URL that is not valid, or not http or https, is not logged at all. A
   * password that is only digits, with no host name, cannot be told from a port: a known limit
   */
  public static @NotNull String url(@Nullable String url) {
    if (url == null) {
      return "(no URL)";
    }

    final int schemeEnd = url.indexOf("://");

    final String scheme = schemeEnd <= 0 ? "" : url.substring(0, schemeEnd);

    if (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) {
      return "(a URL that cannot be read)";
    }

    final int start = schemeEnd + 3;
    int end = url.length();

    for (int i = start; i < url.length(); i++) {
      final char c = url.charAt(i);

      if (c == '?' || c == '#') {
        end = i;
        break;
      }
    }

    final String rest = url.substring(start, end);
    final int slash = rest.indexOf('/');
    String authority = slash < 0 ? rest : rest.substring(0, slash);
    String path = slash < 0 ? "" : rest.substring(slash);

    final int at = authority.lastIndexOf('@');
    if (at >= 0) {
      authority = authority.substring(at + 1);
    }

    final int colon = authority.lastIndexOf(':');
    if (colon > authority.lastIndexOf(']') && !PORT.matcher(authority.substring(colon + 1)).matches()) {
      authority = authority.substring(0, colon);
    }

    // a password with a slash in it ends up in the path (http://user:1/rest@host): then the path is left out
    if (path.indexOf('@') >= 0) {
      path = "";
    }

    final int features = path.indexOf(FEATURES + "/");
    if (features >= 0) {
      path = path.substring(0, features + FEATURES.length());
    }

    final String safe = scheme + "://" + authority + path;

    try {
      new URI(safe);
    } catch (URISyntaxException e) {
      return "(a URL that cannot be read)";
    }

    return safe;
  }

  /**
   * @return what kind of error it is, and of its cause: never its text
   */
  public static @NotNull String error(@Nullable Throwable e) {
    if (e == null) {
      return "an unknown error";
    }

    final Throwable cause = e.getCause();

    if (cause != null && cause != e && cause.getClass() != e.getClass()) {
      return e.getClass().getName() + " (caused by " + cause.getClass().getName() + ")";
    }

    return e.getClass().getName();
  }

  /**
   * @return the feature's key if it has nothing but ASCII letters, digits, _ . and -
   */
  public static @NotNull String key(@Nullable String key) {
    return key != null && KEY.matcher(key).matches() ? key : "(a key that is not valid)";
  }

  /**
   * @return the feature's version if it is a number
   */
  public static @NotNull String version(@Nullable Object version) {
    if (version instanceof Number) {
      return version.toString();
    }

    return version != null && VERSION.matcher(version.toString()).matches() ? version.toString() :
      "(a version that is not a number)";
  }
}
