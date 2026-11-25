package io.github.fifty280.cluster.pilot.hosted.authz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.hosted.HostedCredentialSource;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The per-principal visible-context-name cache behind
 * {@code HostedSubscriptionAuthorizer.authorizeDelivery} and
 * {@code ClusterAuthorizationInterceptor}: a merged-visibility resolution is
 * several JPA round-trips plus per-record AES-GCM decrypts and kubeconfig
 * parses, so the fan-out thread must amortize it behind a short TTL rather
 * than recompute per frame.
 *
 * <p>The REVOKED-visibility guarantee degrades to bounded staleness: a
 * revoked context may keep passing the delivery check for at most the TTL,
 * after which the next lookup re-resolves and sees the revocation.
 */
class VisibleContextCacheTest {

  private final HostedCredentialSource credentials = mock(HostedCredentialSource.class);

  private VisibleContextCache cache(Duration ttl) {
    return new VisibleContextCache(credentials, ttl);
  }

  private static ContextInfo context(String name) {
    return new ContextInfo(name, "https://cluster", true);
  }

  @Test
  void repeated_lookups_within_ttl_resolve_once() {
    when(credentials.contextsFor("user-a", Set.of("team-x")))
        .thenReturn(List.of(context("ctx-a")));
    VisibleContextCache cache = cache(Duration.ofSeconds(30));

    for (int i = 0; i < 10; i++) {
      assertThat(cache.namesFor("user-a", Set.of("team-x"))).containsExactly("ctx-a");
    }

    verify(credentials, times(1)).contextsFor("user-a", Set.of("team-x"));
  }

  @Test
  void expired_entry_resolves_again() throws InterruptedException {
    when(credentials.contextsFor("user-a", Set.of("team-x")))
        .thenReturn(List.of(context("ctx-a")));
    VisibleContextCache cache = cache(Duration.ofMillis(60));

    cache.namesFor("user-a", Set.of("team-x"));
    Thread.sleep(150);
    cache.namesFor("user-a", Set.of("team-x"));

    verify(credentials, times(2)).contextsFor("user-a", Set.of("team-x"));
  }

  @Test
  void revocation_takes_effect_after_ttl() throws InterruptedException {
    when(credentials.contextsFor("user-a", Set.of("team-x")))
        .thenReturn(List.of(context("ctx-a")))
        .thenReturn(List.of());
    VisibleContextCache cache = cache(Duration.ofMillis(60));

    assertThat(cache.namesFor("user-a", Set.of("team-x"))).containsExactly("ctx-a");
    // Within the TTL the stale set still answers — the bounded staleness the
    // TTL buys is documented and pinned by the mid-subscription IT.
    assertThat(cache.namesFor("user-a", Set.of("team-x"))).containsExactly("ctx-a");

    Thread.sleep(150);
    assertThat(cache.namesFor("user-a", Set.of("team-x")))
        .as("post-TTL lookup must re-resolve and observe the revocation")
        .isEmpty();
  }

  @Test
  void refresh_resolves_live_and_replaces_the_entry() {
    when(credentials.contextsFor("user-a", Set.of("team-x")))
        .thenReturn(List.of(context("ctx-a")))
        .thenReturn(List.of());
    VisibleContextCache cache = cache(Duration.ofSeconds(30));

    cache.namesFor("user-a", Set.of("team-x"));

    assertThat(cache.refresh("user-a", Set.of("team-x")))
        .as("refresh must bypass the cached entry — the subscribe path's live check")
        .isEmpty();
    assertThat(cache.namesFor("user-a", Set.of("team-x")))
        .as("the refreshed set replaces the stale entry")
        .isEmpty();

    verify(credentials, times(2)).contextsFor("user-a", Set.of("team-x"));
  }

  @Test
  void distinct_subjects_and_group_sets_have_distinct_entries() {
    when(credentials.contextsFor(eq("user-a"), anySet()))
        .thenReturn(List.of(context("ctx-a")));
    when(credentials.contextsFor(eq("user-b"), anySet()))
        .thenReturn(List.of(context("ctx-b")));
    VisibleContextCache cache = cache(Duration.ofSeconds(30));

    assertThat(cache.namesFor("user-a", Set.of("team-x"))).containsExactly("ctx-a");
    assertThat(cache.namesFor("user-a", Set.of("team-y"))).containsExactly("ctx-a");
    assertThat(cache.namesFor("user-b", Set.of("team-y"))).containsExactly("ctx-b");

    verify(credentials, times(1)).contextsFor("user-a", Set.of("team-x"));
    verify(credentials, times(1)).contextsFor("user-a", Set.of("team-y"));
    verify(credentials, times(1)).contextsFor("user-b", Set.of("team-y"));
  }

  @Test
  void null_subject_resolves_nothing() {
    VisibleContextCache cache = cache(Duration.ofSeconds(30));

    assertThat(cache.namesFor(null, Set.of("team-x"))).isEmpty();
    assertThat(cache.refresh(null, Set.of("team-x"))).isEmpty();

    verifyNoInteractions(credentials);
  }

  @Test
  void invalidate_drops_only_the_named_subjects_entries() {
    when(credentials.contextsFor(eq("user-a"), anySet()))
        .thenReturn(List.of(context("ctx-a")));
    when(credentials.contextsFor(eq("user-b"), anySet()))
        .thenReturn(List.of(context("ctx-b")));
    VisibleContextCache cache = cache(Duration.ofSeconds(30));

    cache.namesFor("user-a", Set.of("team-x"));
    cache.namesFor("user-b", Set.of("team-y"));

    cache.invalidate("user-a");

    cache.namesFor("user-a", Set.of("team-x"));
    cache.namesFor("user-b", Set.of("team-y"));

    verify(credentials, times(2)).contextsFor("user-a", Set.of("team-x"));
    verify(credentials, times(1).description("user-b's entry must survive user-a's invalidation"))
        .contextsFor("user-b", Set.of("team-y"));
  }

  @Test
  void invalidate_all_clears_every_entry() {
    when(credentials.contextsFor(eq("user-a"), anySet()))
        .thenReturn(List.of(context("ctx-a")));
    when(credentials.contextsFor(eq("user-b"), anySet()))
        .thenReturn(List.of(context("ctx-b")));
    VisibleContextCache cache = cache(Duration.ofSeconds(30));

    cache.namesFor("user-a", Set.of("team-x"));
    cache.namesFor("user-b", Set.of("team-y"));

    cache.invalidateAll();

    cache.namesFor("user-a", Set.of("team-x"));
    cache.namesFor("user-b", Set.of("team-y"));

    verify(credentials, times(2)).contextsFor("user-a", Set.of("team-x"));
    verify(credentials, times(2)).contextsFor("user-b", Set.of("team-y"));
  }
}
