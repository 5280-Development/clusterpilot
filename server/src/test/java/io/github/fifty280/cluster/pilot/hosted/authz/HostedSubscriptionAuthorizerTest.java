package io.github.fifty280.cluster.pilot.hosted.authz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.hosted.HostedCredentialSource;
import io.github.fifty280.cluster.pilot.hosted.HostedWsAuthHandshakeInterceptor;
import io.github.fifty280.cluster.pilot.watch.WsFrames;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.socket.WebSocketSession;

/**
 * Fan-out-path contract: {@code authorizeDelivery} runs once per delivered
 * frame per session on the single {@code clusterpilot-ws-fanout} thread, so the
 * merged-visibility resolution (JPA + AES-GCM + kubeconfig parse per record)
 * must be amortized behind the {@link VisibleContextCache} TTL — not
 * recomputed per frame.
 */
class HostedSubscriptionAuthorizerTest {

  private final HostedCredentialSource credentials = mock(HostedCredentialSource.class);

  private HostedSubscriptionAuthorizer authorizer(Duration ttl) {
    return new HostedSubscriptionAuthorizer(new VisibleContextCache(credentials, ttl));
  }

  private static Authentication authentication(String subject, String... groups) {
    Authentication authentication = mock(Authentication.class);
    when(authentication.isAuthenticated()).thenReturn(true);
    when(authentication.getName()).thenReturn(subject);
    Jwt jwt =
        Jwt.withTokenValue("token")
            .header("alg", "none")
            .subject(subject)
            .claim("groups", List.of(groups))
            .build();
    when(authentication.getPrincipal()).thenReturn(jwt);
    return authentication;
  }

  private static WebSocketSession session(Authentication authentication) {
    WebSocketSession session = mock(WebSocketSession.class);
    Map<String, Object> attributes = new HashMap<>();
    if (authentication != null) {
      attributes.put(HostedWsAuthHandshakeInterceptor.PRINCIPAL_ATTRIBUTE, authentication);
    }
    when(session.getAttributes()).thenReturn(attributes);
    return session;
  }

  private static WsFrames.Subscription subscription(String context) {
    return new WsFrames.Subscription(
        WsFrames.CHANNEL_RESOURCES, context, null, "configmaps", null);
  }

  private static WsFrames.Frame frame(String context) {
    return new WsFrames.Frame(
        WsFrames.TYPE_RESOURCE_DELTA,
        WsFrames.CHANNEL_RESOURCES,
        context,
        "default",
        "configmaps",
        Map.of());
  }

  private static ContextInfo context(String name) {
    return new ContextInfo(name, "https://cluster", true);
  }

  @Test
  void delivery_resolves_visibility_once_per_ttl_window_not_per_frame() {
    when(credentials.contextsFor("user-a", Set.of("team-x")))
        .thenReturn(List.of(context("ctx")));
    HostedSubscriptionAuthorizer authorizer = authorizer(Duration.ofSeconds(30));
    WebSocketSession session = session(authentication("user-a", "team-x"));

    for (int i = 0; i < 20; i++) {
      assertThat(authorizer.authorizeDelivery(session, subscription("ctx"), frame("ctx")))
          .isTrue();
      assertThat(authorizer.authorizeDelivery(session, subscription("ctx"), frame("other")))
          .isFalse();
    }

    verify(credentials, times(1)).contextsFor("user-a", Set.of("team-x"));
  }

  @Test
  void delivery_denies_revoked_context_after_ttl() throws InterruptedException {
    when(credentials.contextsFor("user-a", Set.of("team-x")))
        .thenReturn(List.of(context("ctx")))
        .thenReturn(List.of());
    HostedSubscriptionAuthorizer authorizer = authorizer(Duration.ofMillis(60));
    WebSocketSession session = session(authentication("user-a", "team-x"));

    assertThat(authorizer.authorizeDelivery(session, subscription("ctx"), frame("ctx")))
        .isTrue();

    Thread.sleep(150);
    assertThat(authorizer.authorizeDelivery(session, subscription("ctx"), frame("ctx")))
        .as("once the TTL lapses the re-resolved set must refuse the revoked context")
        .isFalse();
  }

  @Test
  void subscribe_resolves_live_so_a_revoked_context_is_denied_immediately() {
    when(credentials.contextsFor("user-a", Set.of("team-x")))
        .thenReturn(List.of(context("ctx")))
        .thenReturn(List.of());
    HostedSubscriptionAuthorizer authorizer = authorizer(Duration.ofSeconds(30));
    WebSocketSession session = session(authentication("user-a", "team-x"));

    // Populate the cache through the delivery path.
    assertThat(authorizer.authorizeDelivery(session, subscription("ctx"), frame("ctx")))
        .isTrue();

    // The entry is still fresh, yet subscribe must consult the live set —
    // re-subscribing to a just-revoked context must not ride the stale entry.
    assertThat(authorizer.authorizeSubscribe(session, subscription("ctx")))
        .as("subscribe resolves live, bypassing the cached entry")
        .isFalse();
  }

  @Test
  void frames_without_a_context_are_always_delivered() {
    HostedSubscriptionAuthorizer authorizer = authorizer(Duration.ofSeconds(30));

    assertThat(
            authorizer.authorizeDelivery(
                session(null), subscription(null), frame(null)))
        .isTrue();
    verify(credentials, times(0))
        .contextsFor(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anySet());
  }

  @Test
  void sessions_without_a_principal_are_denied_context_frames() {
    HostedSubscriptionAuthorizer authorizer = authorizer(Duration.ofSeconds(30));
    WebSocketSession session = session(null);

    assertThat(authorizer.authorizeSubscribe(session, subscription("ctx"))).isFalse();
    assertThat(authorizer.authorizeDelivery(session, subscription("ctx"), frame("ctx")))
        .isFalse();
  }
}
