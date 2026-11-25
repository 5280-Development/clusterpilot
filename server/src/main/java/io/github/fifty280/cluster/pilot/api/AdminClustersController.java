package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.cluster.KubeconfigContexts;
import io.github.fifty280.cluster.pilot.hosted.HostedPrincipal;
import io.github.fifty280.cluster.pilot.hosted.authz.VisibleContextCache;
import io.github.fifty280.cluster.pilot.hosted.registry.AdminClusterEntity;
import io.github.fifty280.cluster.pilot.hosted.registry.AdminClusterRegistry;
import io.github.fifty280.cluster.pilot.hosted.registry.VisibilityService;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashSet;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * REQ-014.5 — admin CRUD over the shared-cluster registry
 * ({@code /api/admin/clusters}). Every operation requires the admin role
 * (a {@code groups}/{@code roles} claim matching
 * {@code clusterpilot.hosted.admin-role}); non-admin callers get 403 before any
 * work happens.
 *
 * <p>Shared kubeconfigs are uploaded as multipart {@code file} parts — the
 * same transport as personal vault uploads — and are sealed by the registry;
 * summaries never carry ciphertext or plaintext. Access policy arrives as
 * comma-separated {@code allowedSubjects} / {@code allowedGroups} values.
 * Hosted-mode only.
 */
@RestController
@Tag(name = "Admin", description = "Hosted cluster registry administration")
@RequestMapping("/api/admin/clusters")
@Profile("hosted")
public class AdminClustersController {

  private final AdminClusterRegistry registry;
  private final VisibilityService visibility;
  private final VisibleContextCache visibleContexts;

  public AdminClustersController(
      AdminClusterRegistry registry,
      VisibilityService visibility,
      VisibleContextCache visibleContexts) {
    this.registry = registry;
    this.visibility = visibility;
    this.visibleContexts = visibleContexts;
  }

  /** A registry entry as the API exposes it — metadata + policy, never material. */
  public record AdminClusterSummary(
      long id,
      String name,
      Set<String> allowedSubjects,
      Set<String> allowedGroups,
      List<String> contexts,
      Instant createdAt,
      Instant updatedAt,
      String createdBy,
      String updatedBy) {}

  @Operation(
      summary = "List managed clusters",
      description = "All shared-cluster registry entries — admin only.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Registry list"),
    @ApiResponse(responseCode = "403", description = "Caller lacks the admin role")
  })
  @GetMapping
  public List<AdminClusterSummary> list() {
    requireAdmin();
    return registry.list().stream().map(this::summary).toList();
  }

  @Operation(
      summary = "Register a shared cluster",
      description =
          "Encrypts and stores a cluster kubeconfig in the shared"
              + " registry with an optional allowedSubjects/allowedGroups"
              + " visibility policy — admin only.")
  @ApiResponses({
    @ApiResponse(responseCode = "201", description = "Registered — entry summary"),
    @ApiResponse(responseCode = "400", description = "Missing name/file or unparseable kubeconfig"),
    @ApiResponse(responseCode = "403", description = "Caller lacks the admin role")
  })
  @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @ResponseStatus(HttpStatus.CREATED)
  public AdminClusterSummary create(
      @RequestParam String name,
      @RequestParam("file") MultipartFile file,
      @RequestParam(required = false) String allowedSubjects,
      @RequestParam(required = false) String allowedGroups)
      throws IOException {
    requireAdmin();
    if (name == null || name.isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name is required");
    }
    if (file == null || file.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "kubeconfig file is required");
    }
    AdminClusterEntity entity =
        registry.create(
            name.trim(),
            file.getBytes(),
            csv(allowedSubjects),
            csv(allowedGroups),
            principal());
    // A new cluster or policy can change any principal's visible set.
    visibleContexts.invalidateAll();
    return summary(entity);
  }

  /**
   * Update: {@code name} and/or a rotated kubeconfig {@code file}, and/or a
   * policy replacement — policy params are replace-when-present (pass an
   * empty value to revoke everyone).
   */
  @Operation(
      summary = "Update a managed cluster",
      description =
          "Replace-when-present update of name, rotated kubeconfig"
              + " file, and/or visibility policy — admin only.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Updated entry summary"),
    @ApiResponse(responseCode = "403", description = "Caller lacks the admin role"),
    @ApiResponse(responseCode = "404", description = "Unknown cluster id")
  })
  @PutMapping(path = "/{id}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public AdminClusterSummary update(
      @PathVariable long id,
      @RequestParam(required = false) String name,
      @RequestParam(required = false) MultipartFile file,
      @RequestParam(required = false) String allowedSubjects,
      @RequestParam(required = false) String allowedGroups)
      throws IOException {
    requireAdmin();
    AdminClusterEntity entity =
        registry.update(
            id,
            name,
            file != null && !file.isEmpty() ? file.getBytes() : null,
            allowedSubjects != null ? csv(allowedSubjects) : null,
            allowedGroups != null ? csv(allowedGroups) : null,
            principal());
    // Policy replacement can grant or revoke for any principal.
    visibleContexts.invalidateAll();
    return summary(entity);
  }

  @Operation(
      summary = "Delete a managed cluster",
      description = "Removes the registry entry — admin only.")
  @ApiResponses({
    @ApiResponse(responseCode = "204", description = "Deleted"),
    @ApiResponse(responseCode = "403", description = "Caller lacks the admin role"),
    @ApiResponse(responseCode = "404", description = "Unknown cluster id")
  })
  @DeleteMapping("/{id}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(
      @Parameter(description = "Registry entry id") @PathVariable long id) {
    requireAdmin();
    registry.delete(id);
    visibleContexts.invalidateAll();
  }

  // ------------------------------------------------------------- internals

  private void requireAdmin() {
    if (!visibility.isAdmin()) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "cluster registry operations require the admin role");
    }
  }

  private static String principal() {
    return HostedPrincipal.currentName()
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
  }

  /** Comma-separated policy param → set; null/blank → empty set. */
  private static Set<String> csv(String value) {
    Set<String> out = new LinkedHashSet<>();
    if (value == null) {
      return out;
    }
    for (String part : value.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        out.add(trimmed);
      }
    }
    return out;
  }

  private AdminClusterSummary summary(AdminClusterEntity entity) {
    List<String> contextNames =
        KubeconfigContexts.list(registry.decrypt(entity)).stream()
            .map(ContextInfo::name)
            .toList();
    return new AdminClusterSummary(
        entity.getId(),
        entity.getName(),
        entity.getAllowedSubjects(),
        entity.getAllowedGroups(),
        contextNames,
        entity.getCreatedAt(),
        entity.getUpdatedAt(),
        entity.getCreatedBy(),
        entity.getUpdatedBy());
  }
}
