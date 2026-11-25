package io.github.fifty280.cluster.pilot.hosted;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * FIX-review-hosted-authorization — the {@code LOCAL} fallback under the
 * hosted profile must be loud, not silent: a call path reaching
 * {@link HostedConnectionOwnerResolver#current()} with no authenticated
 * principal lands connections in the shared single-tenant namespace, so it
 * warns on every occurrence.
 */
class HostedConnectionOwnerResolverTest {

  private final HostedConnectionOwnerResolver resolver = new HostedConnectionOwnerResolver();

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void unauthenticated_call_warns_and_falls_back_to_local() {
    SecurityContextHolder.clearContext();
    Logger logger =
        (Logger) LoggerFactory.getLogger(HostedConnectionOwnerResolver.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      assertThat(resolver.current()).isEqualTo(ConnectionOwnerResolver.LOCAL);

      assertThat(appender.list)
          .as("a hosted call path with no principal must log a warning, not silently fall back")
          .anyMatch(event -> event.getLevel() == Level.WARN);
    } finally {
      logger.detachAppender(appender);
    }
  }
}
