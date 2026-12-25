package todo.backend;

import io.featurehub.client.ClientContext;
import org.jetbrains.annotations.Nullable;

import java.math.BigDecimal;
import java.util.Map;

/**
 * How a todo's title is shown to a user (featurehub-sdk-docs todo-server-tests.yaml todo_api.title_processing), the
 * features evaluated for that user's context. A feature with no value changes nothing.
 */
public final class TodoTitles {
  private TodoTitles() {
  }

  public static @Nullable String process(@Nullable ClientContext fh, @Nullable String title) {
    if (title == null || fh == null) {
      return title;
    }

    if ("buy".equals(title) && fh.isSet("FEATURE_STRING")) {
      title = title + " " + fh.feature("FEATURE_STRING").getString();
    }

    if ("pay".equals(title) && fh.isSet("FEATURE_NUMBER")) {
      title = title + " " + number(fh.feature("FEATURE_NUMBER").getNumber());
    }

    if ("find".equals(title) && fh.isSet("FEATURE_JSON")) {
      final Map<?, ?> json = fh.feature("FEATURE_JSON").getJson(Map.class);
      title = title + " " + (json == null ? null : json.get("foo"));
    }

    if (fh.isEnabled("FEATURE_TITLE_TO_UPPERCASE")) {
      title = title.toUpperCase();
    }

    return title;
  }

  /** The shortest decimal that reads back as the number, with no fraction for a whole number (1, 0, -16746.43). */
  static String number(@Nullable BigDecimal n) {
    if (n == null) {
      return "null";
    }

    final BigDecimal stripped = n.stripTrailingZeros();
    return stripped.signum() == 0 ? "0" : stripped.toPlainString();
  }
}
