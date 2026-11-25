package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.cluster.KubeconfigContexts;
import io.github.fifty280.cluster.pilot.hosted.HostedPrincipal;
import io.github.fifty280.cluster.pilot.hosted.registry.AdminClusterEntity;
import io.github.fifty280.cluster.pilot.hosted.registry.AdminClusterRegistry;
import io.github.fifty280.cluster.pilot.hosted.registry.VisibilityService;
import io.github.fifty280.cluster.pilot.hosted.vault.CredentialVault;
import io.github.fifty280.cluster.pilot.hosted.vault.UserKubeconfigEntity;
import io.github.fifty280.cluster.pilot.hosted.vault.UserKubeconfigRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * REQ-306 — the hosted half of the {@code /start} listing:
 * {@code GET /api/kubeconfigs/saved} aggregates the caller's own vault
 * kubeconfigs ({@code source=private}) and the admin-registry kubeconfigs the
 * caller is permitted to see ({@code source=shared}), so the {@code /start}
 * page reads the same entry shape in both modes:
 * {@code {name, source, addedAt, contexts[]}}.
 *
 * <p>Metadata only — kubeconfig bytes never appear in the response. Context
 * names are read from in-memory decrypts ({@link KubeconfigContexts}), exactly
 * the way {@link AdminClustersController#summary} and
 * {@code VaultCredentialSource} already surface contained contexts.
 *
 * <p>Scope is fail-closed: private entries come from
 * {@code findByOwner(current principal)} so another user's vault rows are
 * unreachable; shared entries come from {@code registry.list()} filtered by
 * {@link VisibilityService#canSee} — an entry the policy excludes contributes
 * nothing, so its existence is not leaked. Uploads/deletes stay on the vault
 * endpoints ({@link KubeconfigsController}) and admin management on
 * {@link AdminClustersController}; this route is read-only.
 *
 * <p>Hosted-mode only — in local mode the route is served by the saved-store
 * controller (IMPL-saved-kubeconfigs-rest).
 */
@RestController
@Tag(name = "Credentials", description = "Kubeconfigs, vault entries and credential sources")
@Profile("hosted")
public class HostedSavedKubeconfigsController {

  private final UserKubeconfigRepository repository;
  private final CredentialVault vault;
  private final AdminClusterRegistry registry;
  private final VisibilityService visibility;

  public HostedSavedKubeconfigsController(
      UserKubeconfigRepository repository,
      CredentialVault vault,
      AdminClusterRegistry registry,
      VisibilityService visibility) {
    this.repository = repository;
    this.vault = vault;
    this.registry = registry;
    this.visibility = visibility;
  }

  /**
   * A saved kubeconfig as the {@code /start} listing exposes it — the same
   * shape local mode returns. {@code source} is {@code "private"} for the
   * caller's own vault entries and {@code "shared"} for registry entries.
   */
  public record SavedKubeconfigEntry(
      String name, String source, Instant addedAt, List<String> contexts) {}

  @Operation(
      summary = "List saved kubeconfigs (hosted)",
      description =
          "Read-only view of the caller's vault uploads + admin-managed"
              + " shared clusters visible to them — metadata only."
              + " Uploads/deletes go through the vault endpoints.")
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Saved-entry list"),
    @ApiResponse(responseCode = "401", description = "No authenticated principal")
  })
  @GetMapping("/api/kubeconfigs/saved")
  public List<SavedKubeconfigEntry> list() {
    String subject =
        HostedPrincipal.currentName()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    var groups = HostedPrincipal.groupClaims();

    List<SavedKubeconfigEntry> entries = new ArrayList<>();
    // Private leg — strictly the caller's own vault rows.
    for (UserKubeconfigEntity entity : repository.findByOwner(subject)) {
      entries.add(
          new SavedKubeconfigEntry(
              entity.getName(),
              "private",
              entity.getCreatedAt(),
              contextNames(vault.decrypt(entity.getNonce(), entity.getCiphertext()))));
    }
    // Shared leg — registry entries the caller's policy admits (admin sees
    // all). canSee re-reads each row: an excluded cluster contributes nothing.
    for (AdminClusterEntity entity : registry.list()) {
      if (visibility.canSee(entity.getId(), subject, groups)) {
        entries.add(
            new SavedKubeconfigEntry(
                entity.getName(),
                "shared",
                entity.getCreatedAt(),
                contextNames(registry.decrypt(entity))));
      }
    }
    entries.sort(Comparator.comparing(SavedKubeconfigEntry::addedAt)
        .thenComparing(SavedKubeconfigEntry::name));
    return entries;
  }

  /** Context names in file order — names only, never server/user material. */
  private static List<String> contextNames(byte[] kubeconfig) {
    return KubeconfigContexts.list(kubeconfig).stream().map(ContextInfo::name).toList();
  }
}
