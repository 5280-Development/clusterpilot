package io.github.fifty280.cluster.pilot.resource;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.resource.KindRegistry.KindDef;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.Row;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * REQ-004.1 — normalized, kind-agnostic table model served from the informer
 * cache (ConOps §5 {@code ResourceService}).
 *
 * <p>{@link #table} resolves the kind through {@link KindRegistry}, reads the
 * {@link ClusterSession} informer store — O(cache), never a re-list per
 * request — and maps each object to a {@link Row} through the registry's
 * declarative column extractors. The first call for a kind starts that kind's
 * informer; a bounded wait for the initial sync keeps the response meaningful
 * for a cold cache.
 */
@Service
public class ResourceService {

  private static final Logger log = LoggerFactory.getLogger(ResourceService.class);

  /** Max wait for an informer's initial list before answering with what we have. */
  private static final Duration SYNC_WAIT = Duration.ofSeconds(10);

  private final ClusterConnectionManager connections;
  private final KindRegistry registry;

  public ResourceService(ClusterConnectionManager connections, KindRegistry registry) {
    this.connections = connections;
    this.registry = registry;
  }

  /**
   * The table model for {@code kind} on {@code context}. When {@code
   * namespace} is non-null, namespaced kinds are filtered to it. Phase-6
   * (ConOps §4): {@code owner} (uid, matched against
   * {@code metadata.ownerReferences}) and {@code selector} (label selector)
   * further filter rows — the seam embedded related tables bind to.
   *
   * @throws UnknownKindException the kind is not in the registry
   * @throws UnknownConnectionException no managed connection for the context
   * @throws LabelSelectorMatcher.SelectorParseException malformed {@code
   *     selector} — mapped to HTTP 400 at the controller
   */
  public TableModel table(
      String context, String kind, String namespace, String owner, String selector) {
    KindDef def =
        registry.resolve(kind).orElseThrow(() -> new UnknownKindException(kind));
    ClusterSession session =
        connections
            .session(context)
            .orElseThrow(() -> new UnknownConnectionException(context));

    // def-aware routing (REQ-104.3): dynamic kinds hit their RDC informer,
    // static kinds the typed one — session.informer(def.type()) alone could
    // not tell CRDs apart (all share GenericKubernetesResource).
    SharedIndexInformer<? extends HasMetadata> informer = def.informer(session);
    awaitSync(informer);

    LabelSelectorMatcher matcher = LabelSelectorMatcher.parse(selector);
    List<Row> rows =
        def.list(session).stream()
            .filter(r -> namespace == null || namespace.equals(namespaceOf(r)))
            .filter(r -> owner == null || owner.isBlank() || ownedBy(r, owner))
            .filter(r -> matcher.matches(labelsOf(r)))
            .map(r -> def.toRow(context, r))
            .sorted(Comparator.comparing(Row::name, Comparator.nullsLast(String::compareTo)))
            .toList();
    return new TableModel(context, def.kind(), def.columns(), rows);
  }

  private static String namespaceOf(HasMetadata resource) {
    return resource.getMetadata() != null ? resource.getMetadata().getNamespace() : null;
  }

  /** {@code resource}'s ownerReferences contain {@code uid}. */
  private static boolean ownedBy(HasMetadata r, String uid) {
    ObjectMeta meta = r.getMetadata();
    if (meta == null || meta.getOwnerReferences() == null) {
      return false;
    }
    return meta.getOwnerReferences().stream().anyMatch(o -> uid.equals(o.getUid()));
  }

  private static Map<String, String> labelsOf(HasMetadata r) {
    ObjectMeta meta = r.getMetadata();
    return meta != null && meta.getLabels() != null ? meta.getLabels() : Map.of();
  }

  /** Bounded wait for the informer's initial list — never blocks past SYNC_WAIT. */
  private void awaitSync(SharedIndexInformer<?> informer) {
    long deadline = System.nanoTime() + SYNC_WAIT.toNanos();
    while (!informer.hasSynced() && System.nanoTime() < deadline) {
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return;
      }
    }
    if (!informer.hasSynced()) {
      log.warn("informer for {} did not sync within {}", informer.getApiTypeClass().getSimpleName(), SYNC_WAIT);
    }
  }

  /** The requested kind is not registered (SRS Appendix 4.1 set). */
  public static class UnknownKindException extends RuntimeException {
    public UnknownKindException(String kind) {
      super("unknown kind: " + kind);
    }
  }
}
