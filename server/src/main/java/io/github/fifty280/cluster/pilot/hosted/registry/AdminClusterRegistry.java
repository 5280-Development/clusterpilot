package io.github.fifty280.cluster.pilot.hosted.registry;

import io.github.fifty280.cluster.pilot.cluster.KubeconfigContexts;
import io.github.fifty280.cluster.pilot.hosted.vault.CredentialVault;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * REQ-014.5 — shared-cluster registry: admin CRUD plus access-policy
 * evaluation.
 *
 * <p>Kubeconfig material is sealed with the same {@link CredentialVault} as
 * personal vault entries (fresh GCM nonce per write); plaintext exists only
 * transiently between upload validation and sealing.
 *
 * <p>Access policy — {@link #permits}: a principal may see a shared cluster
 * when their subject is in {@code allowedSubjects} OR any of their
 * {@code groups}/{@code roles} claim values is in {@code allowedGroups}.
 * An empty policy permits nobody (fail-closed); admins bypass policy via
 * {@link VisibilityService} rather than here.
 */
@Service
@Profile("hosted")
public class AdminClusterRegistry {

  private final AdminClusterRepository repository;
  private final CredentialVault vault;

  public AdminClusterRegistry(AdminClusterRepository repository, CredentialVault vault) {
    this.repository = repository;
    this.vault = vault;
  }

  /** All registered shared clusters, in deterministic creation order. */
  public List<AdminClusterEntity> list() {
    return repository.findAllByOrderByCreatedAtAscIdAsc();
  }

  public Optional<AdminClusterEntity> find(long id) {
    return repository.findById(id);
  }

  /**
   * Registers a shared cluster: validates the kubeconfig, seals it, stores the
   * access policy.
   *
   * @param principal the admin performing the write (audit)
   * @throws ResponseStatusException 400 when the kubeconfig is unparseable
   */
  public AdminClusterEntity create(
      String name,
      byte[] kubeconfig,
      Set<String> allowedSubjects,
      Set<String> allowedGroups,
      String principal) {
    requireParseable(kubeconfig);
    CredentialVault.Encrypted sealed = vault.encrypt(kubeconfig);
    return repository.save(
        new AdminClusterEntity(
            name, sealed.nonce(), sealed.ciphertext(),
            allowedSubjects, allowedGroups, Instant.now(), principal));
  }

  /**
   * Updates a shared cluster. {@code null} arguments keep the current value;
   * a non-null policy set replaces it entirely (empty set = nobody).
   *
   * @throws ResponseStatusException 404 unknown id, 400 unparseable kubeconfig
   */
  public AdminClusterEntity update(
      long id,
      String name,
      byte[] kubeconfig,
      Set<String> allowedSubjects,
      Set<String> allowedGroups,
      String principal) {
    AdminClusterEntity entity =
        repository
            .findById(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    if (name != null && !name.isBlank()) {
      entity.setName(name.trim());
    }
    if (kubeconfig != null) {
      requireParseable(kubeconfig);
      CredentialVault.Encrypted sealed = vault.encrypt(kubeconfig);
      entity.seal(sealed.nonce(), sealed.ciphertext());
    }
    if (allowedSubjects != null) {
      entity.setAllowedSubjects(allowedSubjects);
    }
    if (allowedGroups != null) {
      entity.setAllowedGroups(allowedGroups);
    }
    entity.touch(Instant.now(), principal);
    return repository.save(entity);
  }

  public void delete(long id) {
    AdminClusterEntity entity =
        repository
            .findById(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    repository.delete(entity);
  }

  /**
   * Access policy: does {@code entity} admit a principal with this subject and
   * group/role memberships? Admin bypass is a {@link VisibilityService}
   * concern — this predicate is the pure per-cluster rule.
   */
  public boolean permits(AdminClusterEntity entity, String subject, Set<String> groups) {
    if (subject != null && entity.getAllowedSubjects().contains(subject)) {
      return true;
    }
    if (groups != null) {
      for (String group : groups) {
        if (entity.getAllowedGroups().contains(group)) {
          return true;
        }
      }
    }
    return false;
  }

  /** In-memory decrypt — plaintext exists only for the duration of a call. */
  public byte[] decrypt(AdminClusterEntity entity) {
    return vault.decrypt(entity.getNonce(), entity.getCiphertext());
  }

  private static void requireParseable(byte[] kubeconfig) {
    if (kubeconfig == null || !KubeconfigContexts.isParseable(kubeconfig)) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST, "file is not a valid kubeconfig");
    }
  }
}
