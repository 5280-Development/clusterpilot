package io.github.fifty280.cluster.pilot.yaml;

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
import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.github.fifty280.cluster.pilot.resource.ResourceService.UnknownKindException;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.KubernetesResourceList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * REQ-008.2 — object YAML for the Monaco viewer/editor: fetch the live
 * document, compute a field-level diff, and apply changes as an RFC 7386 JSON
 * merge patch containing <em>only the changed fields</em> — never a
 * full-object PUT.
 *
 * <p>Diff semantics: before comparing, both sides are normalized — the
 * server-managed fields ({@code status} and the {@code metadata} bookkeeping
 * set: uid, resourceVersion, creationTimestamp, managedFields, generation,
 * deletion markers, selfLink) are dropped, so a user who edits the YAML the
 * {@code GET} returned produces a patch limited to their actual change. A
 * field present live but absent from the submitted document becomes an
 * explicit {@code null} — merge-patch "delete this key".
 *
 * <p>The {@link #preview} response carries the exact patch document the
 * caller later PATCHes back through {@link #apply}, so the applied change is
 * precisely what the user previewed.
 */
@Service
public class YamlService {

  /** metadata keys owned by the API server — never part of a user patch. */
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

  /** Unified-diff context radius (lines). */
  private static final int CONTEXT = 3;

  /** Above ~n*m cells, fall back to a whole-document hunk instead of O(nm) LCS. */
  private static final long MAX_DIFF_CELLS = 4_000_000L;

  private final ClusterConnectionManager connections;
  private final KindRegistry registry;

  /** YAML reader/writer — plain block style, no {@code ---} document marker. */
  private final YAMLMapper yaml;

  /** Tree conversion — NON_NULL so absent model fields don't appear as nulls. */
  private final ObjectMapper json;

  public YamlService(ClusterConnectionManager connections, KindRegistry registry) {
    this.connections = connections;
    this.registry = registry;
    this.yaml =
        YAMLMapper.builder(new YAMLFactory())
            .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
            .serializationInclusion(JsonInclude.Include.NON_NULL)
            .build();
    this.json = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
  }

  /** A serialized object document. */
  public record YamlDocument(String yaml) {}

  /** Diff preview: unified diff text + the merge-patch document + a change flag. */
  public record DiffPreview(String diff, JsonNode patch, boolean changed) {}

  /** The submitted YAML failed to parse or is not a mapping — 400. */
  public static class InvalidYamlException extends RuntimeException {
    public InvalidYamlException(String message) {
      super(message);
    }
  }

  /** A structurally invalid request body — 400. */
  public static class InvalidRequestException extends RuntimeException {
    public InvalidRequestException(String message) {
      super(message);
    }
  }

  /** The addressed object does not exist — 404. */
  public static class ObjectNotFoundException extends RuntimeException {
    public ObjectNotFoundException(String kind, String name) {
      super(kind + " '" + name + "' not found");
    }
  }

  // ------------------------------------------------------------------ reads

  /** REQ-008.1 backing read: the live object serialized to YAML. */
  public YamlDocument document(String context, String kind, String namespace, String name) {
    HasMetadata live = fetch(context, kind, namespace, name);
    return new YamlDocument(toYaml(live));
  }

  // ------------------------------------------------------------------ preview

  /**
   * REQ-008.3 — field-level diff between the live object and the submitted
   * YAML. Returns the unified diff for display and the merge-patch document
   * (only changed fields) that {@link #apply} later sends verbatim.
   */
  public DiffPreview preview(
      String context, String kind, String namespace, String name, String submittedYaml) {
    HasMetadata live = fetch(context, kind, namespace, name);
    ObjectNode submitted = parseObject(submittedYaml);

    ObjectNode liveTree = normalize(toYamlTree(live));
    ObjectNode submittedTree = normalize(submitted);

    JsonNode patch = mergePatch(liveTree, submittedTree);
    ObjectNode patchDoc = patch instanceof ObjectNode o ? o : json.createObjectNode();
    String diff = unifiedDiff(toYaml(liveTree), toYaml(submittedTree));
    return new DiffPreview(diff, patchDoc, patch != null);
  }

  // ------------------------------------------------------------------ apply

  /**
   * REQ-008.2 — applies {@code patch} as a JSON merge patch. The document
   * arrives pre-computed by {@link #preview}; it is sent to the API server
   * verbatim — only changed fields, via PATCH, never PUT.
   */
  public YamlDocument apply(
      String context, String kind, String namespace, String name, JsonNode patch) {
    if (!(patch instanceof ObjectNode)) {
      throw new InvalidRequestException("patch must be a JSON object");
    }
    Resource<? extends HasMetadata> resource = handle(context, kind, namespace, name);
    if (resource.get() == null) {
      throw new ObjectNotFoundException(kind, name);
    }
    String patchJson;
    try {
      patchJson = json.writeValueAsString(patch);
    } catch (JsonProcessingException e) {
      throw new InvalidRequestException("patch is not serializable: " + e.getMessage());
    }
    HasMetadata updated = resource.patch(PatchContext.of(PatchType.JSON_MERGE), patchJson);
    if (updated == null) {
      updated = resource.get();
    }
    return new YamlDocument(toYaml(updated));
  }

  // ------------------------------------------------------------------ internals

  private HasMetadata fetch(String context, String kind, String namespace, String name) {
    HasMetadata live = handle(context, kind, namespace, name).get();
    if (live == null) {
      throw new ObjectNotFoundException(kind, name);
    }
    return live;
  }

  /**
   * A resource handle for (kind, namespace, name) on the context's live
   * client. Kind resolves through {@link KindRegistry}; namespaced kinds
   * require an explicit namespace.
   */
  private Resource<? extends HasMetadata> handle(
      String context, String kind, String namespace, String name) {
    KindRegistry.KindDef def =
        registry.resolve(kind).orElseThrow(() -> new UnknownKindException(kind));
    ClusterSession session =
        connections
            .session(context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    KubernetesClient client = session.client();
    // def-aware routing (REQ-104.3): dynamic kinds bind the operation through
    // their RDC — client.resources(GenericKubernetesResource.class) has no
    // group/version/plural to address.
    MixedOperation<? extends HasMetadata, ? extends KubernetesResourceList<? extends HasMetadata>,
            ? extends Resource<? extends HasMetadata>> op = def.operation(client);
    if (def.namespaced()) {
      if (namespace == null || namespace.isBlank()) {
        throw new InvalidRequestException("namespace is required for kind '" + kind + "'");
      }
      return op.inNamespace(namespace).withName(name);
    }
    return op.withName(name);
  }

  /** Parses one YAML document; must be a mapping at the root. */
  private ObjectNode parseObject(String submittedYaml) {
    if (submittedYaml == null || submittedYaml.isBlank()) {
      throw new InvalidYamlException("empty YAML document");
    }
    JsonNode tree;
    try {
      tree = yaml.readTree(submittedYaml);
    } catch (Exception e) {
      throw new InvalidYamlException("invalid YAML: " + e.getMessage());
    }
    if (!(tree instanceof ObjectNode object)) {
      throw new InvalidYamlException("expected a YAML mapping at the document root");
    }
    return object;
  }

  /** Live object → YAML text → parsed tree, so both diff sides share YAML typing. */
  private ObjectNode toYamlTree(HasMetadata live) {
    JsonNode tree;
    try {
      tree = yaml.readTree(toYaml(live));
    } catch (Exception e) {
      throw new IllegalStateException("live object did not round-trip through YAML", e);
    }
    return (ObjectNode) tree;
  }

  /**
   * Drops fields the user cannot own: {@code status} (a subresource — never
   * part of a spec patch) and the API-server bookkeeping under
   * {@code metadata}. Without this, the YAML the {@code GET} returned would
   * diff as a mass deletion of managed fields.
   */
  private static ObjectNode normalize(ObjectNode tree) {
    ObjectNode copy = tree.deepCopy();
    copy.remove("status");
    if (copy.get("metadata") instanceof ObjectNode meta) {
      meta.remove(MANAGED_METADATA);
    }
    return copy;
  }

  /**
   * RFC 7386 merge patch from {@code live} to {@code submitted}: objects
   * recurse (only differing fields kept), scalars/arrays replace wholesale,
   * keys absent in {@code submitted} become {@code null} (delete). Returns
   * {@code null} when the subtrees are equal.
   */
  private static JsonNode mergePatch(JsonNode live, JsonNode submitted) {
    if (Objects.equals(live, submitted)) {
      return null;
    }
    if (live instanceof ObjectNode liveObj && submitted instanceof ObjectNode subObj) {
      ObjectNode patch = liveObj.objectNode();
      for (Map.Entry<String, JsonNode> e : subObj.properties()) {
        JsonNode liveVal = liveObj.get(e.getKey());
        if (liveVal == null) {
          patch.set(e.getKey(), e.getValue());
        } else {
          JsonNode sub = mergePatch(liveVal, e.getValue());
          if (sub != null) {
            patch.set(e.getKey(), sub);
          }
        }
      }
      for (Iterator<String> it = liveObj.fieldNames(); it.hasNext(); ) {
        String key = it.next();
        if (!subObj.has(key)) {
          patch.putNull(key);
        }
      }
      return patch.isEmpty() ? null : patch;
    }
    return submitted;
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

  // ------------------------------------------------------------------ unified diff

  private record Op(char tag, String line) {
    boolean isContext() {
      return tag == ' ';
    }
  }

  /**
   * Line-based unified diff ({@code --- live / +++ submitted}, {@code @@}
   * hunks, {@value #CONTEXT} context lines). Used for the apply preview — the
   * user sees exactly the lines the merge patch changes.
   */
  static String unifiedDiff(String before, String after) {
    String[] a = before.split("\n", -1);
    String[] b = after.split("\n", -1);
    int n = a.length;
    int m = b.length;
    if (n > 0 && a[n - 1].isEmpty()) {
      n--; // trailing newline is not a line
    }
    if (m > 0 && b[m - 1].isEmpty()) {
      m--;
    }

    List<Op> ops;
    if ((long) n * m <= MAX_DIFF_CELLS) {
      ops = lcsOps(a, n, b, m);
    } else {
      // document too large for O(nm) LCS — whole-file replacement hunk
      ops = new ArrayList<>(n + m);
      for (int i = 0; i < n; i++) {
        ops.add(new Op('-', a[i]));
      }
      for (int j = 0; j < m; j++) {
        ops.add(new Op('+', b[j]));
      }
    }

    StringBuilder out = new StringBuilder();
    out.append("--- live\n+++ submitted\n");
    int idx = 0;
    while (true) {
      int changeStart = -1;
      for (int k = idx; k < ops.size(); k++) {
        if (!ops.get(k).isContext()) {
          changeStart = k;
          break;
        }
      }
      if (changeStart < 0) {
        break;
      }
      int lo = Math.max(idx, changeStart - CONTEXT);
      int hi = changeStart + 1;
      // merge following changes separated by ≤ 2*CONTEXT context lines
      while (true) {
        int next = -1;
        for (int k = hi; k < ops.size() && k <= hi + 2 * CONTEXT; k++) {
          if (!ops.get(k).isContext()) {
            next = k;
            break;
          }
        }
        if (next < 0) {
          break;
        }
        hi = next + 1;
      }
      hi = Math.min(ops.size(), hi + CONTEXT);

      int oldStart = 1;
      int newStart = 1;
      for (int k = 0; k < lo; k++) {
        Op op = ops.get(k);
        if (op.tag != '+') {
          oldStart++;
        }
        if (op.tag != '-') {
          newStart++;
        }
      }
      int oldCount = 0;
      int newCount = 0;
      for (int k = lo; k < hi; k++) {
        Op op = ops.get(k);
        if (op.tag != '+') {
          oldCount++;
        }
        if (op.tag != '-') {
          newCount++;
        }
      }
      out.append("@@ -")
          .append(oldStart)
          .append(',')
          .append(oldCount)
          .append(" +")
          .append(newStart)
          .append(',')
          .append(newCount)
          .append(" @@\n");
      for (int k = lo; k < hi; k++) {
        Op op = ops.get(k);
        out.append(op.tag).append(op.line).append('\n');
      }
      idx = hi;
    }
    return out.toString();
  }

  /** Classic LCS: backtrack an op list of context/'-'/'+' lines. */
  private static List<Op> lcsOps(String[] a, int n, String[] b, int m) {
    int[][] lcs = new int[n + 1][m + 1];
    for (int i = n - 1; i >= 0; i--) {
      for (int j = m - 1; j >= 0; j--) {
        lcs[i][j] =
            a[i].equals(b[j])
                ? lcs[i + 1][j + 1] + 1
                : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
      }
    }
    List<Op> ops = new ArrayList<>(Math.max(n, m));
    int i = 0;
    int j = 0;
    while (i < n && j < m) {
      if (a[i].equals(b[j])) {
        ops.add(new Op(' ', a[i]));
        i++;
        j++;
      } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
        ops.add(new Op('-', a[i]));
        i++;
      } else {
        ops.add(new Op('+', b[j]));
        j++;
      }
    }
    while (i < n) {
      ops.add(new Op('-', a[i]));
      i++;
    }
    while (j < m) {
      ops.add(new Op('+', b[j]));
      j++;
    }
    return ops;
  }
}
