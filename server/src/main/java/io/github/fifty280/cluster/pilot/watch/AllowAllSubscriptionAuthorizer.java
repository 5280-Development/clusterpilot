package io.github.fifty280.cluster.pilot.watch;

import org.springframework.web.socket.WebSocketSession;

/**
 * Default {@link SubscriptionAuthorizer} — permits every subscription and
 * frame. Registered by {@code WebSocketConfig} via
 * {@code @ConditionalOnMissingBean}; hosted mode replaces it with the scoped
 * implementation (IMPL-hosted-authorization) without touching this class.
 */
public class AllowAllSubscriptionAuthorizer implements SubscriptionAuthorizer {

  @Override
  public boolean authorizeSubscribe(
      WebSocketSession session, WsFrames.Subscription subscription) {
    return true;
  }
}
