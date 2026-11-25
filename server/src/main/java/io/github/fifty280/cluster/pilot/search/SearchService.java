package io.github.fifty280.cluster.pilot.search;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.crd.CrdDiscoveryService;
import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.github.fifty280.cluster.pilot.search.dto.SearchHit;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * REQ-201.1 — the live resource-name search behind
 * {@code GET /api/clusters/{ctx}/search}: a bounded, cache-local scan of the
 * context's informer stores, answering {@link SearchHit}s the palette routes
 * on.
 *
 * <p><b>Cache-local (D1).</b> Every read goes through {@code
 * KindDef.list(session)} — the informer store, never a per-request LIST.
 * First use of a kind demand-starts its informer (a one-time LIST+WATCH,
 * then cache-local); that warm-up is the intended design, and the gate
 * forbids per-request/per-keystroke fan-out, not informer start.
 *
 * <p><b>Kind selection.</b> All registered kinds are scanned, restricted by
 * the optional {@code kinds} filter (each token resolves through {@link
 * KindRegistry#resolve} — plural, singular or kind name; unknown tokens
 * select nothing). Dynamic (CRD) kinds are additionally scoped to the
 * requesting session's own discoveries via {@link CrdDiscoveryService#claims}
 * — same convention as {@code KindsController}: without it a search would
 * demand-start a retrying informer for a CRD that does not exist on this
 * cluster.
 *
 * <p><b>Scoping.</b> The session resolves through the
 * caller-principal-scoped {@link ClusterConnectionManager#session}, so a
 * hosted caller can only ever search their own connections — an unknown or
 * unowned context surfaces as {@link UnknownConnectionException} → 404.
 */
@Service
public class SearchService {

  /** Result bound when {@code limit} is absent or non-positive. */
  public static final int DEFAULT_LIMIT = 50;

  /** Hard ceiling on returned hits — {@code limit} above this is clamped. */
  public static final int MAX_LIMIT = 100;

  private final ClusterConnectionManager connections;
  private final ConnectionOwnerResolver ownerResolver;
  private final KindRegistry registry;
  private final CrdDiscoveryService discovery;

  public SearchService(
      ClusterConnectionManager connections,
      ConnectionOwnerResolver ownerResolver,
      KindRegistry registry,
      CrdDiscoveryService discovery) {
    this.connections = connections;
    this.ownerResolver = ownerResolver;
    this.registry = registry;
    this.discovery = discovery;
  }

  /**
   * The hits for {@code q} on {@code context}, at most {@code limit}
   * (default {@value #DEFAULT_LIMIT}, clamped to {@value #MAX_LIMIT}).
   * An empty or blank {@code q} returns an empty list — never a dump of the
   * cache.
   *
   * @param kinds optional kind filter; each token resolves through {@link
   *     KindRegistry#resolve} (comma-separated spellings accepted). {@code
   *     null} scans every registered kind claimed by this session.
   * @throws UnknownConnectionException no managed connection for the context
   */
  public List<SearchHit> search(String context, String q, List<String> kinds, Integer limit) {
    // Session resolution first: an unknown/unowned context 404s regardless
    // of the query — same convention as every /api/clusters/{ctx} endpoint.
    String owner = ownerResolver.current();
    ClusterSession session =
        connections
            .session(owner, context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    if (q == null || q.isBlank()) {
      return List.of();
    }
    int effective = effectiveLimit(limit);
    Set<String> selected = selectKinds(kinds);
    String needle = q.trim().toLowerCase(Locale.ROOT);

    List<SearchHit> hits = new ArrayList<>();
    for (KindRegistry.KindDef def : registry.kinds()) {
      if (selected != null && !selected.contains(def.kind())) {
        continue;
      }
      if (def.rdc() != null && !discovery.claims(owner, context, def.kind())) {
        continue;
      }
      for (HasMetadata resource : def.list(session)) {
        ObjectMeta meta = resource.getMetadata();
        String name = meta != null ? meta.getName() : null;
        if (name == null || !name.toLowerCase(Locale.ROOT).contains(needle)) {
          continue;
        }
        hits.add(
            new SearchHit(context, def.kind(), def.kindName(), meta.getNamespace(), name));
        // Bounded scan: stop as soon as the limit is filled — also stops
        // demand-starting further informers on a cold cache.
        if (hits.size() >= effective) {
          return List.copyOf(hits);
        }
      }
    }
    return List.copyOf(hits);
  }

  /** {@code limit} normalization: absent/non-positive → default; over-max → clamped. */
  static int effectiveLimit(Integer limit) {
    if (limit == null || limit < 1) {
      return DEFAULT_LIMIT;
    }
    return Math.min(limit, MAX_LIMIT);
  }

  /**
   * Canonical registry keys selected by {@code kinds} tokens — {@code null}
   * when no filter was given (scan everything). Each token resolves through
   * {@link KindRegistry#resolve}; unknown spellings select nothing.
   */
  private Set<String> selectKinds(List<String> kinds) {
    if (kinds == null) {
      return null;
    }
    Set<String> selected = new HashSet<>();
    for (String token : kinds) {
      if (token == null) {
        continue;
      }
      // Spring already splits ?kinds=a,b — the extra split keeps the service
      // honest for direct callers passing comma-joined strings.
      for (String part : token.split(",")) {
        String spelling = part.trim();
        if (!spelling.isEmpty()) {
          registry.resolve(spelling).ifPresent(def -> selected.add(def.kind()));
        }
      }
    }
    return selected;
  }
}
