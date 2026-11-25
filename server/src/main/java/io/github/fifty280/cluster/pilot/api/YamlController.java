package io.github.fifty280.cluster.pilot.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.resource.ResourceService.UnknownKindException;
import io.github.fifty280.cluster.pilot.yaml.YamlService;
import io.github.fifty280.cluster.pilot.yaml.YamlService.DiffPreview;
import io.github.fifty280.cluster.pilot.yaml.YamlService.InvalidRequestException;
import io.github.fifty280.cluster.pilot.yaml.YamlService.InvalidYamlException;
import io.github.fifty280.cluster.pilot.yaml.YamlService.ObjectNotFoundException;
import io.github.fifty280.cluster.pilot.yaml.YamlService.YamlDocument;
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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-008 — YAML endpoints for the viewer/editor:
 * {@code GET /api/clusters/{context}/kinds/{kind}/{name}/yaml} returns the
 * live document; {@code POST .../yaml/diff} previews the field-level diff;
 * {@code PATCH .../yaml} applies the previewed merge patch.
 *
 * <p>Routes live under {@code /api/clusters/**}, so the mutating verbs are
 * covered by {@code MutationPolicyInterceptor} automatically — a
 * protected-and-locked connection denies the PATCH (and the diff POST, which
 * is likewise a mutating-method request) before any code here runs.
 */
@Tag(name = "Resources", description = "Resource lists, details, YAML views and diffs")
@RestController
@RequestMapping("/api/clusters/{context}/kinds/{kind}/{name}")
public class YamlController {

  private final YamlService yamlService;

  public YamlController(YamlService yamlService) {
    this.yamlService = yamlService;
  }

  /** The live object as YAML. */
  @Operation(
      summary = "Object as YAML",
      description = "The live Kubernetes object rendered as a YAML document.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "YAML document"),
    @ApiResponse(
        responseCode = "404",
        description =
            "Object, kind, or connection not found — body is"
                + " {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "502",
        description =
            "Upstream cluster rejected the read — body is"
                + " {\"error\": \"…\"}")
  })
  @GetMapping("/yaml")
  YamlDocument yaml(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(description = "Kind key (plural or group-qualified)")
          @PathVariable
          String kind,
      @Parameter(description = "Object name") @PathVariable String name,
      @Parameter(description = "Object namespace (namespaced kinds)")
          @RequestParam(required = false)
          String namespace) {
    return yamlService.document(context, kind, namespace, name);
  }

  /**
   * Unified-diff preview + the merge-patch document for the submitted YAML.
   * Invalid YAML is rejected 400.
   */
  @Operation(
      summary = "Preview a YAML edit",
      description =
          "Field-level unified diff plus the merge-patch document for"
              + " the submitted YAML — the editor's preview step."
              + " Mutating method: denied 403 on a protected, ungranted"
              + " connection.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Diff preview + merge patch"),
    @ApiResponse(
        responseCode = "400",
        description =
            "Missing {\"yaml\": …} body or unparseable YAML — body is"
                + " {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "403",
        description =
            "mutation_denied — connection is protected/read-only and"
                + " the grant header does not satisfy the policy"),
    @ApiResponse(
        responseCode = "404",
        description =
            "Object, kind, or connection not found — body is"
                + " {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "502",
        description =
            "Upstream cluster rejected the request — body is"
                + " {\"error\": \"…\"}")
  })
  @PostMapping("/yaml/diff")
  DiffPreview diff(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(description = "Kind key (plural or group-qualified)")
          @PathVariable
          String kind,
      @Parameter(description = "Object name") @PathVariable String name,
      @Parameter(description = "Object namespace (namespaced kinds)")
          @RequestParam(required = false)
          String namespace,
      @RequestBody(required = false) DiffRequest body) {
    if (body == null || body.yaml() == null) {
      throw new InvalidRequestException("request body must be {\"yaml\": \"...\"}");
    }
    return yamlService.preview(context, kind, namespace, name, body.yaml());
  }

  /** Applies the patch document previously returned by {@link #diff}. */
  @Operation(
      summary = "Apply a YAML edit",
      description =
          "Merges the patch document returned by the diff preview into"
              + " the live object. Mutating method: denied 403 on a"
              + " protected, ungranted connection.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Updated object rendered as YAML"),
    @ApiResponse(
        responseCode = "400",
        description =
            "Missing {\"patch\": …} body or malformed patch — body is"
                + " {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "403",
        description =
            "mutation_denied — connection is protected/read-only and"
                + " the grant header does not satisfy the policy"),
    @ApiResponse(
        responseCode = "404",
        description =
            "Object, kind, or connection not found — body is"
                + " {\"error\": \"…\"}"),
    @ApiResponse(
        responseCode = "409",
        description =
            "Cluster-side conflict — the API server rejected the patch"
                + " with a standard 4xx surfaced verbatim; non-4xx"
                + " becomes 502"),
    @ApiResponse(
        responseCode = "502",
        description =
            "Upstream cluster rejected the patch — body is"
                + " {\"error\": \"…\"}")
  })
  @PatchMapping("/yaml")
  YamlDocument apply(
      @Parameter(description = "Connected context name")
          @PathVariable
          String context,
      @Parameter(description = "Kind key (plural or group-qualified)")
          @PathVariable
          String kind,
      @Parameter(description = "Object name") @PathVariable String name,
      @Parameter(description = "Object namespace (namespaced kinds)")
          @RequestParam(required = false)
          String namespace,
      @RequestBody(required = false) ApplyRequest body) {
    if (body == null || body.patch() == null) {
      throw new InvalidRequestException("request body must be {\"patch\": {...}}");
    }
    return yamlService.apply(context, kind, namespace, name, body.patch());
  }

  public record DiffRequest(String yaml) {}

  public record ApplyRequest(JsonNode patch) {}

  @ExceptionHandler({InvalidYamlException.class, InvalidRequestException.class})
  ResponseEntity<Map<String, String>> badRequest(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler({
    ObjectNotFoundException.class,
    UnknownKindException.class,
    UnknownConnectionException.class
  })
  ResponseEntity<Map<String, String>> notFound(RuntimeException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  /** The API server rejected the patch — surface its status/message verbatim. */
  @ExceptionHandler(KubernetesClientException.class)
  ResponseEntity<Map<String, String>> clusterError(KubernetesClientException e) {
    int code = e.getCode();
    // resolve() (not valueOf): a non-standard 4xx — e.g. 499 from a proxy in
    // front of the API server — has no enum constant and must not throw into
    // an unhandled 500.
    HttpStatus resolved = HttpStatus.resolve(code);
    HttpStatus status =
        code >= 400 && code < 500 && resolved != null ? resolved : HttpStatus.BAD_GATEWAY;
    return ResponseEntity.status(status)
        .body(Map.of("error", e.getMessage() != null ? e.getMessage() : "cluster error"));
  }
}
