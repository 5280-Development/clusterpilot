package io.github.fifty280.cluster.pilot.hosted.authz;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.hosted.HostedCredentialSource;
import io.github.fifty280.cluster.pilot.hosted.HostedModeProperties;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * REQ-014.6 — per-principal cache of the merged visible-context-<i>name</i>
 * set (personal vault + permitted shared clusters via
 * {@link HostedCredentialSource#contextsFor}).
 *
 * <p><b>Why it exists.</b> Resolving the merged set costs ≥3 JPA round-trips
 * plus an AES-GCM decrypt and a full kubeconfig YAML parse per record. The
 * WS {@code authorizeDelivery} check runs once per delivered frame per
 * session on the single {@code clusterpilot-ws-fanout} thread, and
 * {@code ClusterAuthorizationInterceptor} runs the same sweep per HTTP
 * request — unamortized, that saturates the fan-out thread under informer
 * churn and backs up its unbounded queue. With this cache the per-frame /
 * per-request check is a {@code Set.contains} on a small immutable set.
 *
 * <p><b>Revocation semantics — write-invalidation + TTL backstop.</b> The
 * cache is the only weakening of the REVOKED-visibility guarantee, and the
 * staleness is bounded two ways:
 * <ul>
 *   <li><b>Write-invalidation (primary).</b> The known write edges flush
 *       affected entries on commit: {@code KubeconfigsController}
 *       upload/delete calls {@link #invalidate} for the caller, and
 *       {@code AdminClustersController} create/update/delete calls
 *       {@link #invalidateAll} (one cluster's policy can affect any
 *       principal). Grant and revocation through the API therefore take
 *       effect on the next check — and an upload-then-connect flow never
 *       sees a stale miss.
 *   <li><b>TTL (backstop).</b> Entries also expire after
 *       {@code clusterpilot.hosted.authorization-cache-ttl} (default {@code 5s}),
 *       covering any mutator that bypasses the API edge (direct DB writes,
 *       future code paths). A revoked context may keep passing the
 *       delivery/interceptor check for at most that long — the TTL trades a
 *       few seconds of worst-case stale delivery for O(1) frames;
 *       revocation is an admin-rate event while delivery is a delta-rate
 *       event, so the bound is cheap.
 *   <li>Subscribe-time checks do <b>not</b> ride the cache:
 *       {@code HostedSubscriptionAuthorizer.authorizeSubscribe} calls
 *       {@link #refresh}, so a re-subscribe naming a just-revoked context is
 *       denied immediately, not within TTL.
 *   <li>The check still fails closed on error — a resolution that throws
 *       simply does not populate the entry.
 * </ul>
 *
 * <p>Entries are keyed by {@code (subject, group-claims)} so a token re-issued
 * with different memberships gets a distinct entry. Stale entries are reused
 * until expiry and swept lazily once the map grows past
 * {@value #SWEEP_THRESHOLD} keys; entries for disconnected sessions simply
 * expire, which bounds memory for all practical principal counts.
 */
@Component
@Profile("hosted")
public class VisibleContextCache {

  /** Above this many keys, a store first sweeps expired entries. */
  private static final int SWEEP_THRESHOLD = 1024;

  private record Key(String subject, Set<String> groups) {}

  private record Entry(Set<String> names, long expiresAtNanos) {}

  private final HostedCredentialSource credentials;
  private final long ttlNanos;
  private final ConcurrentMap<Key, Entry> entries = new ConcurrentHashMap<>();

  @Autowired
  public VisibleContextCache(
      HostedCredentialSource credentials, HostedModeProperties properties) {
    this(credentials, properties.authorizationCacheTtl());
  }

  /** Test-visible constructor: explicit TTL. */
  VisibleContextCache(HostedCredentialSource credentials, Duration ttl) {
    this.credentials = credentials;
    this.ttlNanos = ttl.toNanos();
  }

  /**
   * The cached merged visible-context-name set for this principal —
   * re-resolved at most once per TTL window. The fast path for
   * {@code authorizeDelivery} and {@code ClusterAuthorizationInterceptor}.
   */
  public Set<String> namesFor(String subject, Set<String> groups) {
    if (subject == null) {
      return Set.of();
    }
    Key key = new Key(subject, groups == null ? Set.of() : Set.copyOf(groups));
    Entry cached = entries.get(key);
    if (cached != null && System.nanoTime() < cached.expiresAtNanos()) {
      return cached.names();
    }
    return resolve(key);
  }

  /**
   * Resolves live and replaces the cached entry — the subscribe path uses
   * this so a re-subscribe naming a just-revoked context is denied
   * immediately rather than riding a stale entry.
   */
  public Set<String> refresh(String subject, Set<String> groups) {
    if (subject == null) {
      return Set.of();
    }
    return resolve(new Key(subject, groups == null ? Set.of() : Set.copyOf(groups)));
  }

  /**
   * Drops every cached entry for {@code subject} — called by the personal-
   * vault write path ({@code KubeconfigsController} upload/delete) so a
   * grant or revocation through the vault takes effect on the next check
   * rather than at TTL expiry.
   */
  public void invalidate(String subject) {
    entries.keySet().removeIf(key -> key.subject().equals(subject));
  }

  /**
   * Drops every cached entry — called by the shared-registry write path
   * ({@code AdminClustersController} create/update/delete), since one
   * cluster's access policy can affect any principal's visible set.
   * Registry writes are admin-rate, so the flush is cheap.
   */
  public void invalidateAll() {
    entries.clear();
  }

  private Set<String> resolve(Key key) {
    Set<String> names = new LinkedHashSet<>();
    for (ContextInfo context : credentials.contextsFor(key.subject(), key.groups())) {
      names.add(context.name());
    }
    Set<String> immutable = Set.copyOf(names);
    if (entries.size() >= SWEEP_THRESHOLD) {
      long now = System.nanoTime();
      entries.entrySet().removeIf(e -> now >= e.getValue().expiresAtNanos());
    }
    entries.put(key, new Entry(immutable, System.nanoTime() + ttlNanos));
    return immutable;
  }
}
