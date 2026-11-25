package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.diff.DiffService;
import io.github.fifty280.cluster.pilot.diff.DiffService.DiffOptions;
import io.github.fifty280.cluster.pilot.diff.DiffService.DiffTarget;
import io.github.fifty280.cluster.pilot.diff.DiffService.DiffTargetNotFoundException;
import io.github.fifty280.cluster.pilot.diff.DiffService.Ref;
import io.github.fifty280.cluster.pilot.diff.dto.DiffDocuments;
import io.github.fifty280.cluster.pilot.resource.ResourceService.UnknownKindException;
import io.github.fifty280.cluster.pilot.yaml.YamlService.InvalidRequestException;
import io.github.fifty280.cluster.pilot.yaml.YamlService.ObjectNotFoundException;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-103.2 — {@code GET /api/clusters/{context}/diff} resolves the two
 * documents of a resource diff in one response: the live source object plus
 * the comparison target selected by query params.
 *
 * <p>Target selection: {@code ?target=last-applied} resolves the source's
 * {@code kubectl.kubernetes.io/last-applied-configuration} annotation; any
 * {@code target*} parameter selects a live target — each of
 * {@code targetContext} / {@code targetNamespace} / {@code targetKind} /
 * {@code targetName} defaults to the corresponding source value, so
 * {@code &targetContext=prod} alone diffs the same object across clusters and
 * {@code &targetName=x} diffs a sibling in the same namespace. The two forms
 * are mutually exclusive (400 on conflict) and at least one is required (400
 * on neither).
 *
 * <p>The route lives under {@code /api/clusters/{ctx}}, so hosted-mode
 * authorization scoping is automatic. The <em>target</em> context is checked
 * the same way implicitly: it resolves through the caller-principal-scoped
 * session map, so an unknown-or-unowned target context surfaces as
 * {@link UnknownConnectionException} → 404 — a hosted caller can never reach
 * another user's session by naming its context.
 */
@Tag(name = "Resources", description = "Resource lists, details, YAML views and diffs")
@RestController
@RequestMapping("/api/clusters/{context}")
public class DiffController {

  private static final String LAST_APPLIED = "last-applied";

  private final DiffService diffService;

  public DiffController(DiffService diffService) {
    this.diffService = diffService;
  }

  /**
   * The {source, target} document pair for one diff.
   *
   * @param kind source kind (plural, singular, or API kind — registry aliases)
   * @param namespace source namespace; required for namespaced kinds
   * @param name source object name
   * @param target {@code "last-applied"} for the annotation target; absent
   *     when a live target is addressed via {@code target*} params
   * @param ignoreMeta REQ-208.1 — reduce {@code metadata} to
   *     {@code name}/{@code namespace} on both documents (labels,
   *     annotations, all other keys dropped)
   * @param ignoreStatus REQ-208.1 — drop {@code status} on both documents
   *     (baseline normalization already does so; the flag is
   *     contract-complete)
   */
  @Operation(
      summary = "Diff two resource documents",
      description =
          "Resolves the source object plus a comparison target — either"
              + " the kubectl last-applied annotation (target="
              + " last-applied) or a live object addressed by target*"
              + " params (each defaults to the source value).")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Document pair"),
    @ApiResponse(
        responseCode = "400",
        description =
            "Missing diff target, unknown target value, or"
                + " target=last-applied combined with target* params —"
                + " body is {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "404",
        description =
            "Source or target object, kind, or connection not found —"
                + " body is {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "502",
        description =
            "Upstream cluster rejected a read (e.g. RBAC-denied on the"
                + " target) — standard 4xx surfaced verbatim,"
                + " non-4xx becomes 502 — body is {\"error\": \"…\"}")
  })
  @GetMapping("/diff")
  DiffDocuments diff(
      @Parameter(description = "Source context name")
          @PathVariable
          String context,
      @Parameter(description = "Source kind (registry alias)")
          @RequestParam
          String kind,
      @Parameter(description = "Source namespace (namespaced kinds)")
          @RequestParam(required = false)
          String namespace,
      @Parameter(description = "Source object name")
          @RequestParam
          String name,
      @Parameter(
              description =
                  "'last-applied' selects the kubectl annotation target;"
                      + " omit to address a live target")
          @RequestParam(required = false)
          String target,
      @Parameter(description = "Target context (default: source context)")
          @RequestParam(required = false)
          String targetContext,
      @Parameter(
              description = "Target namespace (default: source namespace)")
          @RequestParam(required = false)
          String targetNamespace,
      @Parameter(description = "Target kind (default: source kind)")
          @RequestParam(required = false)
          String targetKind,
      @Parameter(description = "Target name (default: source name)")
          @RequestParam(required = false)
          String targetName,
      @Parameter(
              description =
                  "Reduce metadata to name/namespace on both documents")
          @RequestParam(defaultValue = "false")
          boolean ignoreMeta,
      @Parameter(description = "Drop status on both documents")
          @RequestParam(defaultValue = "false")
          boolean ignoreStatus) {
    Ref source = new Ref(context, kind, namespace, name);
    boolean lastApplied = target != null && !target.isBlank();
    if (lastApplied && !LAST_APPLIED.equals(target)) {
      throw new InvalidRequestException(
          "unknown target '" + target + "' — use '" + LAST_APPLIED
              + "' or address a live target with targetContext/targetNamespace"
              + "/targetKind/targetName");
    }
    boolean liveParams =
        present(targetContext) || present(targetNamespace) || present(targetKind)
            || present(targetName);
    if (lastApplied && liveParams) {
      throw new InvalidRequestException(
          "target=last-applied cannot be combined with target* parameters");
    }
    DiffTarget diffTarget;
    if (lastApplied) {
      diffTarget = new DiffTarget.LastApplied();
    } else if (liveParams) {
      diffTarget =
          new DiffTarget.Live(
              new Ref(
                  present(targetContext) ? targetContext : context,
                  present(targetKind) ? targetKind : kind,
                  present(targetNamespace) ? targetNamespace : namespace,
                  present(targetName) ? targetName : name));
    } else {
      throw new InvalidRequestException(
          "missing diff target — pass target=" + LAST_APPLIED
              + " or targetContext/targetNamespace/targetKind/targetName");
    }
    return diffService.diff(source, diffTarget, new DiffOptions(ignoreMeta, ignoreStatus));
  }

  private static boolean present(String param) {
    return param != null && !param.isBlank();
  }

  @ExceptionHandler(InvalidRequestException.class)
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler({
    ObjectNotFoundException.class,
    DiffTargetNotFoundException.class,
    UnknownKindException.class,
    UnknownConnectionException.class
  })
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  /**
   * The API server rejected a read — e.g. RBAC-denied on a real target
   * cluster. Same convention as {@link YamlController}: standard 4xx
   * surfaced verbatim, anything else (incl. non-standard codes) → 502.
   */
  @ExceptionHandler(KubernetesClientException.class)
  ResponseEntity<Map<String, String>> clusterError(KubernetesClientException e) {
    int code = e.getCode();
    HttpStatus resolved = HttpStatus.resolve(code);
    HttpStatus status =
        code >= 400 && code < 500 && resolved != null ? resolved : HttpStatus.BAD_GATEWAY;
    return ResponseEntity.status(status)
        .body(Map.of("error", e.getMessage() != null ? e.getMessage() : "cluster error"));
  }
}
