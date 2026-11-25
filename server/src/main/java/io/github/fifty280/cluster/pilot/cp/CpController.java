package io.github.fifty280.cluster.pilot.cp;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cp.CpService.CpExecException;
import io.github.fifty280.cluster.pilot.cp.CpService.CpDownload;
import io.github.fifty280.cluster.pilot.cp.CpService.PodNotFoundException;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REQ-902 — pod file transfer ({@code kubectl cp}) under
 * {@code /api/clusters/{ctx}/pods/{ns}/{name}/cp}:
 *
 * <ul>
 *   <li>{@code GET /download?path=&container=} streams a
 *       {@code application/x-tar} archive of {@code path} produced by a
 *       remote {@code tar cf - -C <dir> <base>} exec.
 *   <li>{@code PUT /upload?path=&container=} accepts a tar archive as the
 *       request body and pipes it to a remote {@code tar xf - -C <path>}
 *       exec; the archive's contents land under {@code path}.
 * </ul>
 *
 * <p><b>Policy.</b> The routes live under {@code /api/clusters/**}, so
 * {@code MutationPolicyInterceptor} gates the PUT automatically: a
 * read-only or protected-and-locked connection is denied ({@code 403
 * mutation_denied}) before any code here runs. The GET is a safe method
 * and always passes the interceptor.
 *
 * <p><b>Hosted mode (REQ-914).</b> The mappings are active in both
 * profiles: {@link CpService} resolves the caller's owner-scoped
 * {@code (owner, context)} session, and {@code /api/clusters/**} gets the
 * hosted context-authorization interceptor automatically — a context
 * outside the caller's visible set answers the flat 404 (invisible ==
 * unknown) before this code runs.
 *
 * <p><b>Error mapping.</b> Missing/blank {@code path} and a non-tar or
 * empty upload body → {@code 400}; an unknown context or pod →
 * {@code 404}; an exec-open failure, a remote tar's non-zero exit, or a
 * stream failure → {@code 502}. Bodies carry the codebase's
 * {@code {"error": "…"}} shape. A download whose remote tar fails before
 * producing output still maps to 502 (nothing has been committed); one
 * that dies mid-archive surfaces as a truncated stream.
 */
@RestController
@Tag(name = "Observability", description = "Metrics, log histograms and pod file transfer")
@RequestMapping("/api/clusters/{ctx}/pods/{ns}/{name}/cp")
public class CpController {

  /** Response media type for the streamed archive — no Content-Length (chunked). */
  static final String TAR_MEDIA_TYPE = "application/x-tar";

  private final CpService cp;

  public CpController(CpService cp) {
    this.cp = cp;
  }

  @Operation(
      summary = "Download a file or directory from a pod",
      description =
          "kubectl cp from the pod: streams a tar archive of the requested"
              + " path, produced by a remote 'tar cf - -C <dir> <base>' exec."
              + " The response has no Content-Length — it is chunked while"
              + " the remote tar streams. A remote tar failure before any"
              + " output (e.g. a path that does not exist) answers 502; a"
              + " failure mid-archive truncates the stream. Available in"
              + " local and hosted modes (owner-scoped sessions).")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Tar archive of the requested path",
        content =
            @Content(
                mediaType = CpController.TAR_MEDIA_TYPE,
                schema = @Schema(type = "string", format = "binary"))),
    @ApiResponse(responseCode = "400", description = "Missing/blank path — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "404", description = "Unknown context or pod — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Exec open failed or remote tar exited non-zero — {\"error\": \"…\"}")
  })
  @GetMapping("/download")
  public void download(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Pod namespace") @PathVariable String ns,
      @Parameter(description = "Pod name") @PathVariable String name,
      @Parameter(description = "Path inside the container to archive", required = true)
          @RequestParam
          String path,
      @Parameter(description = "Container name — defaults to the pod's first container")
          @RequestParam(required = false)
          String container,
      HttpServletResponse response)
      throws IOException {
    CpDownload transfer = cp.openDownload(ctx, ns, name, path, container);
    response.setContentType(TAR_MEDIA_TYPE);
    response.setHeader(
        HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + ".tar\"");
    cp.streamDownload(transfer, response.getOutputStream());
  }

  @Operation(
      summary = "Upload a tar archive into a pod",
      description =
          "kubectl cp to the pod: the request body is a tar archive piped"
              + " to a remote 'tar xf - -C <path>' exec, so the archive's"
              + " contents are extracted under path. Mutating — the"
              + " MutationPolicyInterceptor denies it (403 mutation_denied)"
              + " on read-only or protected-and-locked connections."
              + " Available in local and hosted modes (owner-scoped"
              + " sessions).")
  @io.swagger.v3.oas.annotations.parameters.RequestBody(
      description = "Tar archive to extract under path",
      required = true,
      content =
          @Content(
              mediaType = CpController.TAR_MEDIA_TYPE,
              schema = @Schema(type = "string", format = "binary")))
  @ApiResponses({
    @ApiResponse(responseCode = "204", description = "Archive extracted"),
    @ApiResponse(responseCode = "400", description = "Missing/blank path or a non-tar/empty body — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "403", description = "mutation_denied — protected/read-only connection"),
    @ApiResponse(responseCode = "404", description = "Unknown context or pod — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "502", description = "Exec open failed or remote tar exited non-zero — {\"error\": \"…\"}")
  })
  @PutMapping("/upload")
  public ResponseEntity<Void> upload(
      @Parameter(description = "Connected context name") @PathVariable String ctx,
      @Parameter(description = "Pod namespace") @PathVariable String ns,
      @Parameter(description = "Pod name") @PathVariable String name,
      @Parameter(description = "Directory inside the container to extract into", required = true)
          @RequestParam
          String path,
      @Parameter(description = "Container name — defaults to the pod's first container")
          @RequestParam(required = false)
          String container,
      InputStream body)
      throws IOException {
    cp.upload(ctx, ns, name, path, container, body);
    return ResponseEntity.noContent().build();
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String, String>> badRequest(
      IllegalArgumentException e, HttpServletResponse response) {
    resetForJsonError(response);
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler({UnknownConnectionException.class, PodNotFoundException.class})
  ResponseEntity<Map<String, String>> notFound(
      RuntimeException e, HttpServletResponse response) {
    resetForJsonError(response);
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler({CpExecException.class, IOException.class})
  ResponseEntity<Map<String, String>> execFailed(Exception e, HttpServletResponse response) {
    resetForJsonError(response);
    String message = e.getMessage() != null ? e.getMessage() : "file transfer failed";
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", message));
  }

  /** Mirror the API server's 4xx (e.g. an RBAC denial on the pod GET); anything else is a gateway error. */
  @ExceptionHandler(KubernetesClientException.class)
  ResponseEntity<Map<String, String>> upstream(
      KubernetesClientException e, HttpServletResponse response) {
    resetForJsonError(response);
    int code = e.getCode();
    HttpStatus resolved = HttpStatus.resolve(code);
    HttpStatus status =
        code >= 400 && code < 500 && resolved != null ? resolved : HttpStatus.BAD_GATEWAY;
    String message = e.getMessage() != null ? e.getMessage() : "cluster error";
    return ResponseEntity.status(status).body(Map.of("error", message));
  }

  /**
   * {@code download} presets {@code Content-Type: application/x-tar} +
   * {@code Content-Disposition} before streaming — an error raised later
   * (remote tar's non-zero exit, a stream failure) must clear those
   * presets or the {@code {"error": "…"}} body can't be converted for the
   * tar media type. Only possible while the response is uncommitted —
   * {@link CpService#streamDownload} never flushes before the exit check.
   */
  private static void resetForJsonError(HttpServletResponse response) {
    if (!response.isCommitted()) {
      response.reset();
    }
  }
}
