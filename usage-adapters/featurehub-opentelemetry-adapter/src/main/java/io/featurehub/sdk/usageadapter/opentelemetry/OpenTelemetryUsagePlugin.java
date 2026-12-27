package io.featurehub.sdk.usageadapter.opentelemetry;

import io.featurehub.client.usage.UsageEvent;
import io.featurehub.client.usage.UsageEventName;
import io.featurehub.client.usage.UsagePlugin;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

public class OpenTelemetryUsagePlugin extends UsagePlugin {
  private static final Logger log = LoggerFactory.getLogger(OpenTelemetryUsagePlugin.class);

  private final String prefix;
  private final boolean attachAsSpanEvents;

  public OpenTelemetryUsagePlugin(String prefix) {
    this(prefix, "true".equals(System.getenv("FEATUREHUB_OTEL_SPAN_AS_EVENTS")));
  }

  public OpenTelemetryUsagePlugin() {
    this("featurehub.");
  }

  /** Package-private constructor for testing; bypasses env-var lookup. */
  OpenTelemetryUsagePlugin(String prefix, boolean attachAsSpanEvents) {
    this.prefix = prefix;
    this.attachAsSpanEvents = attachAsSpanEvents;
    log.info("[featurehubsdk] open telemetry {} logger enabled", attachAsSpanEvents ? "span" : "event");
  }

  @Override
  public void send(UsageEvent event) {
    final Span current = Span.current();
    if (current != null && event instanceof UsageEventName) {
      final String name = ((UsageEventName) event).getEventName();

      final Map<String, ?> usageAttributes = event.toMap();

      // the user's context is not logged (featurehub-protocol.yaml featurehub_edge.request_url.in_logs)
      log.trace("opentelemetry - logging {}", name);

      if (!usageAttributes.isEmpty()) {
        final AttributesBuilder builder = Attributes.builder();

        if (attachAsSpanEvents) {
          defaultEventParams.forEach((k, v) -> putMe(k, v, builder));
          usageAttributes.forEach((k, v) -> putMe(k, v, builder));

          current.addEvent(prefix(name), builder.build(), Instant.now());
        } else {
          defaultEventParams.forEach((k, v) -> putMe(k, v, builder));
          usageAttributes.forEach((k, v) -> putMe(k, v, builder));

          current.setAllAttributes(builder.build());
        }
      }
    }
  }

  private String prefix(String name) {
    return prefix + name;
  }

  private void putMe(String k, Object v, AttributesBuilder builder) {
    if (v instanceof List) {
      List<?> list = (List<?>) v;
      final String result = list.stream().filter(Objects::nonNull).map(Object::toString).collect(Collectors.joining(","));
      builder.put(prefix(k), result);
    } else if (v != null) {
      builder.put(prefix(k), v.toString());
    }
  }
}
