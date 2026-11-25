package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.hosted.HostedPrincipal;
import io.github.fifty280.cluster.pilot.hosted.authz.VisibleContextCache;
import io.github.fifty280.cluster.pilot.hosted.vault.CredentialVault;
import io.github.fifty280.cluster.pilot.hosted.vault.UserKubeconfigEntity;
import io.github.fifty280.cluster.pilot.hosted.vault.UserKubeconfigRepository;
import io.fabric8.kubernetes.client.internal.KubeConfigUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Comparator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * REQ-014.4 — personal kubeconfig management: an authenticated user uploads,
 * lists, and deletes their own vault entries. Every operation is scoped to the
 * caller's principal; addressing another user's entry id returns 404 (the
 * entry's existence is not leaked).
 *
 * <p>Hosted-mode only — in local mode the filesystem kubeconfig is the
 * credential source and this controller is not registered.
 */
@Tag(name = "Credentials", description = "Kubeconfigs, vault entries and credential sources")
@RestController
@RequestMapping("/api/kubeconfigs")
@Profile("hosted")
public class KubeconfigsController {

  private final UserKubeconfigRepository repository;
  private final CredentialVault vault;
  private final VisibleContextCache visibleContexts;

  public KubeconfigsController(
      UserKubeconfigRepository repository,
      CredentialVault vault,
      VisibleContextCache visibleContexts) {
    this.repository = repository;
    this.vault = vault;
    this.visibleContexts = visibleContexts;
  }

  /** A vault entry as the API exposes it — never ciphertext or plaintext. */
  public record KubeconfigSummary(long id, String name, Instant createdAt) {}

  @Operation(
      summary = "Upload a kubeconfig",
      description =
          "Encrypts and stores the file in the caller's vault;"
              + " scoped to the authenticated principal. Hosted mode only.")
  @ApiResponses({
    @ApiResponse(responseCode = "201", description = "Stored — entry metadata"),
    @ApiResponse(responseCode = "400", description = "Missing name/file or unparseable kubeconfig — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "401", description = "No authenticated principal")
  })
  @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @ResponseStatus(HttpStatus.CREATED)
  public KubeconfigSummary upload(
      @Parameter(description = "Display name for the entry")
          @RequestParam String name,
      @Parameter(description = "Kubeconfig file (multipart)")
          @RequestParam("file") MultipartFile file) throws IOException {
    String owner = currentOwner();
    if (name == null || name.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name is required");
    }
    if (file == null || file.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "kubeconfig file is required");
    }
    byte[] plaintext = file.getBytes();
    if (!isParseableKubeconfig(plaintext)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "file is not a valid kubeconfig");
    }
    CredentialVault.Encrypted sealed = vault.encrypt(plaintext);
    UserKubeconfigEntity entity =
        repository.save(
            new UserKubeconfigEntity(
                owner, name.trim(), sealed.nonce(), sealed.ciphertext(), Instant.now()));
    // The caller's visible set changed — drop their cached entries so the
    // new context is connectable immediately, not at TTL expiry.
    visibleContexts.invalidate(owner);
    return summary(entity);
  }

  @Operation(
      summary = "List vault entries",
      description = "The caller's uploaded kubeconfigs — metadata only.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Entry list"),
    @ApiResponse(responseCode = "401", description = "No authenticated principal")
  })
  @GetMapping
  public List<KubeconfigSummary> list() {
    return repository.findByOwner(currentOwner()).stream()
        .sorted(Comparator.comparing(UserKubeconfigEntity::getCreatedAt))
        .map(KubeconfigsController::summary)
        .toList();
  }

  @Operation(
      summary = "Delete a vault entry",
      description =
          "Removes the caller's entry; another owner's id also returns"
              + " 404 — existence is not leaked.")
  @ApiResponses({
    @ApiResponse(responseCode = "204", description = "Deleted"),
    @ApiResponse(responseCode = "401", description = "No authenticated principal"),
    @ApiResponse(responseCode = "404", description = "Unknown id — {\"error\": \"…\"}")
  })
  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      @Parameter(description = "Vault entry id") @PathVariable long id) {
    String owner = currentOwner();
    UserKubeconfigEntity entity =
        repository
            .findByIdAndOwner(id, owner)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    repository.delete(entity);
    visibleContexts.invalidate(owner);
  }

  /**
   * Surface the rejection reason in an {@code {"error": …}} body — the
   * same contract {@link SavedKubeconfigsController} uses — so the
   * {@code /start} upload flow can show <i>why</i> an upload failed
   * (REQ-304.3). Without this handler Boot's default error body drops the
   * {@link ResponseStatusException} reason and the client only sees the
   * status phrase (REVIEW-start-page Important #2). A reason-less throw
   * (404/401) falls back to the status string.
   */
  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String, String>> statusFailure(ResponseStatusException e) {
    String reason = e.getReason();
    return ResponseEntity.status(e.getStatusCode())
        .body(Map.of("error", reason != null ? reason : e.getStatusCode().toString()));
  }

  private static String currentOwner() {
    return HostedPrincipal.currentName()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
  }

  private static KubeconfigSummary summary(UserKubeconfigEntity entity) {
    return new KubeconfigSummary(entity.getId(), entity.getName(), entity.getCreatedAt());
  }

  /** Rejects uploads that aren't a kubeconfig with at least one context. */
  private static boolean isParseableKubeconfig(byte[] bytes) {
    try {
      var config =
          KubeConfigUtils.parseConfigFromString(new String(bytes, StandardCharsets.UTF_8));
      return config != null && config.getContexts() != null && !config.getContexts().isEmpty();
    } catch (Exception e) {
      return false;
    }
  }
}
