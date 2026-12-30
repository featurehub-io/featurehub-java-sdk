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
  private static final String CANNOT_BE_READ = "(a URL that cannot be read)";

  private SafeLog() {
  }

  /**
   * @return the URL's scheme, host and port, and nothing else: never its user and password, path, query or fragment
   * (featurehub-protocol.yaml featurehub_edge.request_url.in_logs, 1.28.4). A mistyped URL can put a password anywhere:
   * in the port (http://user:password/path), or after the host (http://user:1/pass?word@host, where the SDK may already
   * have taken the query off), and a path has the API key. A port that is not a number is left out, and a URL that is
   * not valid, or not http or https, is not logged at all. A password that is only digits, with no host name, cannot
   * be told from a port: a known limit
   */
  public static @NotNull String url(@Nullable String url) {
    if (url == null) {
      return "(no URL)";
    }

    final int schemeEnd = url.indexOf("://");
    final String scheme = schemeEnd <= 0 ? "" : url.substring(0, schemeEnd);

    if (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) {
      return CANNOT_BE_READ;
    }

    final int start = schemeEnd + 3;
    int end = url.length();

    for (int i = start; i < url.length(); i++) {
      final char c = url.charAt(i);

      if (c == '/' || c == '?' || c == '#') {
        end = i;
        break;
      }
    }

    String authority = url.substring(start, end);

    final int at = authority.lastIndexOf('@');
    if (at >= 0) {
      authority = authority.substring(at + 1);
    }

    final int colon = authority.lastIndexOf(':');
    if (colon > authority.lastIndexOf(']') && !PORT.matcher(authority.substring(colon + 1)).matches()) {
      authority = authority.substring(0, colon);
    }

    final String safe = scheme + "://" + authority;

    try {
      // a server's host name and port, not a registry name (http://password%40host, whose host is not valid)
      new URI(safe).parseServerAuthority();
    } catch (URISyntaxException e) {
      return CANNOT_BE_READ;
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
