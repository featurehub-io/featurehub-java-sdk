package io.featurehub.client.utils;

import io.featurehub.javascript.JavascriptObjectMapper;
import java.util.Collection;
import java.util.Map;
import java.util.StringJoiner;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Writes a map or list as JSON with everything it holds. A mapper may leave out empty and null values (the Jackson 2
 * one does), but in an application's own JSON "", [], {} and null all mean something, so only the keys and simple
 * values are written by the mapper.
 */
public final class JsonText {
  private JsonText() {
  }

  public static @NotNull String write(@NotNull JavascriptObjectMapper mapper, @Nullable Object value) {
    if (value == null) {
      return "null";
    }

    if (value instanceof Map) {
      final StringJoiner object = new StringJoiner(",", "{", "}");
      ((Map<?, ?>) value).forEach((k, v) -> object.add(simple(mapper, String.valueOf(k)) + ":" + write(mapper, v)));
      return object.toString();
    }

    if (value instanceof Collection) {
      final StringJoiner array = new StringJoiner(",", "[", "]");
      ((Collection<?>) value).forEach(v -> array.add(write(mapper, v)));
      return array.toString();
    }

    if (value instanceof Double && !Double.isFinite((Double) value) ||
        value instanceof Float && !Float.isFinite((Float) value)) {
      return "null"; // JSON has no NaN or Infinity, this is what JavaScript writes
    }

    return simple(mapper, value);
  }

  private static String simple(JavascriptObjectMapper mapper, Object value) {
    final String json = mapper.writeValueAsString(value);

    if (json == null) {
      throw new IllegalArgumentException("unable to write a " + value.getClass().getName() + " as JSON");
    }

    return json;
  }
}
