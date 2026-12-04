package io.github.fifty280.cluster.pilot.diff;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.diff.dto.DiffDocuments;
import io.github.fifty280.cluster.pilot.diff.dto.DiffDocuments.SourceDocument;
import io.github.fifty280.cluster.pilot.diff.dto.DiffDocuments.TargetDocument;
import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.github.fifty280.cluster.pilot.resource.ResourceService.UnknownKindException;
import io.github.fifty280.cluster.pilot.yaml.YamlService.InvalidRequestException;
import io.github.fifty280.cluster.pilot.yaml.YamlService.ObjectNotFoundException;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.KubernetesResourceList;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * REQ-103.1 — resolves the two documents of a resource diff, on demand with
 * no cache (ConOps §5 DiffService).
 *
 * <p>The source is always a live object: (context, kind, namespace, name) via
 * {@link #Ref}. The target is a {@link DiffTarget} — either
 * {@link DiffTarget.LastApplied}, resolved from the source object's
 * {@code kubectl.kubernetes.io/last-applied-configuration} annotation, or
 * {@link DiffTarget.Live}, another live object addressed the same way and
 * allowed to live on a different connected context (cross-cluster diffs).
 * The target context resolves through the caller-principal-scoped
 * {@link ClusterConnectionManager#session(String)}, so a hosted caller can
 * only ever reach their own sessions — an unreachable target context surfaces
 * as {@link UnknownConnectionException} (404), never another user's data.
 *
 * <p>Both sides are normalized before serialization exactly as
 * {@code YamlService} does for its diff inputs — {@code status} and the
 * {@code metadata} bookkeeping set are dropped — so the pair diffs on
 * meaningful content. The last-applied annotation itself is additionally
 * stripped: it is apply bookkeeping (a whole embedded JSON blob) that would
 * otherwise dominate every diff. The annotation <em>target</em> is emitted as
 * its own normalized YAML document — parsed from the embedded JSON, not
 * returned as raw annotation text.
 */
@Service
public class DiffService {

  /** kubectl apply's bookkeeping annotation — the last-applied target source. */
  public static final String LAST_APPLIED_ANNOTATION =
      "kubectl.kubernetes.io/last-applied-configuration";

  /** metadata keys owned by the API server — never meaningful diff content. */
  private static final Set<String> MANAGED_METADATA =
      Set.of(
          "creationTimestamp",
          "deletionGracePeriodSeconds",
          "deletionTimestamp",
          "generation",
          "managedFields",
          "resourceVersion",
          "selfLink",
          "uid");

  private final ClusterConnectionManager connections;
  private final KindRegistry registry;

  /** YAML reader/writer — plain block style, no {@code ---} document marker. */
  private final YAMLMapper yaml;

  /** JSON reader for the embedded last-applied annotation document. */
  private final ObjectMapper json;

  public DiffService(ClusterConnectionManager connections, KindRegistry registry) {
    this.connections = connections;
    this.registry = registry;
    this.yaml =
        YAMLMapper.builder(new YAMLFactory())
            .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build();
    this.json = new ObjectMapper();
  }

  /** Identity of one live diff side: a named object on a connected context. */
  public record Ref(String context, String kind, String namespace, String name) {}

  /**
   * REQ-208.1 — normalization toggles layered on top of the baseline strip.
   *
   * <p>{@code ignoreMeta} reduces {@code metadata} to the object's identity
   * ({@code name}/{@code namespace}) — labels, annotations, and every other
   * key are dropped, so metadata churn never produces diff hunks.
   * {@code ignoreStatus} drops {@code status} — which the baseline
   * normalization already does unconditionally (a subresource is never
   * meaningful diff content), so the flag is contract-complete rather than
   * behavior-changing: it can only ask for what the baseline guarantees.
   * {@link #DEFAULT} reproduces the pre-flag normalization byte-for-byte —
   * the flags only tighten the strip.
   */
  public record DiffOptions(boolean ignoreMeta, boolean ignoreStatus) {

    /** Baseline normalization — no flag-driven tightening. */
    public static final DiffOptions DEFAULT = new DiffOptions(false, false);
  }

  /** How the comparison document is resolved. */
  public sealed interface DiffTarget {

    /** The source object's last-applied-configuration annotation. */
    record LastApplied() implements DiffTarget {}

    /** Another live object — any connected context, namespace, kind, name. */
    record Live(Ref ref) implements DiffTarget {}
  }

  /**
   * The comparison side could not be resolved — the target object does not
   * exist, or the last-applied annotation is absent/undecodable. Maps to a
   * structured 404; never an empty document.
   */
  public static class DiffTargetNotFoundException extends RuntimeException {
    public DiffTargetNotFoundException(String message) {
      super(message);
    }
  }

  /**
   * Resolves the diff pair for {@code source}: the live source document plus
   * the target document selected by {@code target}.
   *
   * @throws ObjectNotFoundException the source object does not exist
   * @throws DiffTargetNotFoundException the target object or annotation does
   *     not exist
   * @throws UnknownKindException the kind is not in the registry
   * @throws UnknownConnectionException no managed connection for the source
   *     or target context
   * @throws InvalidRequestException a namespaced kind was addressed without a
   *     namespace
   */
  public DiffDocuments diff(Ref source, DiffTarget target) {
    return diff(source, target, DiffOptions.DEFAULT);
  }

  /**
   * Same resolution as {@link #diff(Ref, DiffTarget)} with the REQ-208.1
   * normalization options applied identically to both documents — source and
   * target, live and last-applied alike.
   */
  public DiffDocuments diff(Ref source, DiffTarget target, DiffOptions options) {
    HasMetadata live = fetchSource(source);
    SourceDocument sourceDoc =
        new SourceDocument(
            source.context(),
            namespaceOf(live),
            kindNameOf(live),
            live.getMetadata().getName(),
            toYaml(normalize(toTree(live), options)));
    TargetDocument targetDoc =
        switch (target) {
          case DiffTarget.LastApplied ignored -> lastApplied(source, live, options);
          case DiffTarget.Live remote -> liveTarget(remote.ref(), options);
        };
    return new DiffDocuments(sourceDoc, targetDoc);
  }

  // ------------------------------------------------------------------ targets

  /**
   * The last-applied target: the source's annotation value is a JSON document
   * — parse it, normalize it, and emit it as YAML so it composes with the
   * live side in a diff editor.
   */
  private TargetDocument lastApplied(Ref source, HasMetadata live, DiffOptions options) {
    Map<String, String> annotations =
        live.getMetadata() != null ? live.getMetadata().getAnnotations() : null;
    String embedded = annotations != null ? annotations.get(LAST_APPLIED_ANNOTATION) : null;
    if (embedded == null || embedded.isBlank()) {
      throw new DiffTargetNotFoundException(
          "no " + LAST_APPLIED_ANNOTATION + " annotation on " + describe(source));
    }
    JsonNode parsed;
    try {
      parsed = json.readTree(embedded);
    } catch (JsonProcessingException e) {
      throw new DiffTargetNotFoundException(
          LAST_APPLIED_ANNOTATION + " annotation on " + describe(source)
              + " is not valid JSON: " + e.getOriginalMessage());
    }
    if (!(parsed instanceof ObjectNode applied)) {
      throw new DiffTargetNotFoundException(
          LAST_APPLIED_ANNOTATION + " annotation on " + describe(source)
              + " is not a JSON object");
    }
    return new TargetDocument(LAST_APPLIED_ANNOTATION, toYaml(normalize(applied, options)));
  }

  /** The live target: another object resolved through its own session. */
  private TargetDocument liveTarget(Ref ref, DiffOptions options) {
    HasMetadata remote = fetchTarget(ref);
    return new TargetDocument(describe(ref), toYaml(normalize(toTree(remote), options)));
  }

  // ------------------------------------------------------------------ fetch

  private HasMetadata fetchSource(Ref ref) {
    HasMetadata live = get(ref);
    if (live == null) {
      throw new ObjectNotFoundException(ref.kind(), ref.name());
    }
    return live;
  }

  private HasMetadata fetchTarget(Ref ref) {
    HasMetadata live = get(ref);
    if (live == null) {
      throw new DiffTargetNotFoundException(describe(ref) + " not found");
    }
    return live;
  }

  /**
   * Live GET for one ref, {@code null} when the object does not exist. Kind
   * resolves through {@link KindRegistry}; the context resolves through the
   * caller-principal-scoped session map — cross-context targets can only ever
   * reach the caller's own connections.
   */
  private HasMetadata get(Ref ref) {
    KindRegistry.KindDef def =
        registry.resolve(ref.kind()).orElseThrow(() -> new UnknownKindException(ref.kind()));
    ClusterSession session =
        connections
            .session(ref.context())
            .orElseThrow(() -> new UnknownConnectionException(ref.context()));
    // KindDef.operation is the single routing point (REQ-104.3): static kinds
    // bind client.resources(type); dynamic kinds bind the CRD's
    // group/version/plural — resources(GenericKubernetesResource.class) has
    // no annotations to derive a g/v/p from and throws for every CR diff
    // (FIX-review-crd-list-watch F-1).
    MixedOperation<
            ? extends HasMetadata,
            ? extends KubernetesResourceList<? extends HasMetadata>,
            ? extends Resource<? extends HasMetadata>>
        op = def.operation(session.client());
    Resource<? extends HasMetadata> resource;
    if (def.namespaced()) {
      if (ref.namespace() == null || ref.namespace().isBlank()) {
        throw new InvalidRequestException("namespace is required for kind '" + ref.kind() + "'");
      }
      resource = op.inNamespace(ref.namespace()).withName(ref.name());
    } else {
      resource = op.withName(ref.name());
    }
    return resource.get();
  }

  // ------------------------------------------------------------------ documents

  /** Live object → parsed tree, sharing the YAML mapper's typing. */
  private ObjectNode toTree(HasMetadata live) {
    try {
      return (ObjectNode) yaml.readTree(toYaml(live));
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("live object did not round-trip through YAML", e);
    }
  }

  /**
   * Drops fields that are not meaningful diff content: {@code status} (a
   * subresource), the API-server bookkeeping under {@code metadata}, and the
   * last-applied annotation itself — without this the annotation's embedded
   * JSON blob appears on the live side of every apply-vs-live diff.
   *
   * <p>REQ-208.1 tightening: under {@code options.ignoreMeta()} the metadata
   * strip reduces to {@code retain(name, namespace)} — labels, annotations,
   * and every other key drop in one step (subsuming the bookkeeping strip).
   * {@code options.ignoreStatus()} requests the status drop the baseline
   * already performs, so flag-less output stays byte-identical.
   */
  private static ObjectNode normalize(ObjectNode tree, DiffOptions options) {
    ObjectNode copy = tree.deepCopy();
    copy.remove("status");
    if (copy.get("metadata") instanceof ObjectNode meta) {
      if (options.ignoreMeta()) {
        meta.retain("name", "namespace");
      } else {
        meta.remove(MANAGED_METADATA);
        if (meta.get("annotations") instanceof ObjectNode annotations) {
          annotations.remove(LAST_APPLIED_ANNOTATION);
          if (annotations.isEmpty()) {
            meta.remove("annotations");
          }
        }
      }
    }
    return copy;
  }

  private String toYaml(Object value) {
    try {
      if (value instanceof HasMetadata) {
        // fabric8 8.x model types carry jackson-3-only serializers (Quantity,
        // IntOrString, …) — route through the client's own mapper, then
        // re-parse into this pipeline's Jackson 2 tree so the emitted YAML
        // keeps its style (block, no doc marker, non-null).
        value = json.readTree(Serialization.asJson(value));
      }
      return yaml.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("object not serializable to YAML", e);
    }
  }

  /** Display form of a ref: {@code context/namespace/kind/name}. */
  private static String describe(Ref ref) {
    return ref.context()
        + "/"
        + (ref.namespace() != null ? ref.namespace() + "/" : "")
        + ref.kind()
        + "/"
        + ref.name();
  }

  private static String namespaceOf(HasMetadata live) {
    return live.getMetadata() != null ? live.getMetadata().getNamespace() : null;
  }

  private static String kindNameOf(HasMetadata live) {
    String kind = live.getKind();
    return kind != null ? kind : live.getClass().getSimpleName();
  }
}
