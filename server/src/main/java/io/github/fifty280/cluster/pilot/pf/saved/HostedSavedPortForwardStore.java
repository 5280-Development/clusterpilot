package io.github.fifty280.cluster.pilot.pf.saved;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * REQ-206.1 — hosted-mode {@link SavedPortForwardStore}: owner-namespaced JPA
 * storage, the same seam shape as the credential vault
 * ({@code UserKubeconfigRepository} + {@code VaultCredentialSource}). The
 * {@code owner} argument is the authenticated principal passed down by the
 * caller; every query is owner-scoped so a record is unreachable through a
 * foreign principal — isolation is structural (owner column + owner-scoped
 * queries + {@code (owner, name)} uniqueness), not policy.
 */
@Component
@Profile("hosted")
public class HostedSavedPortForwardStore implements SavedPortForwardStore {

  private final SavedPortForwardRepository repository;

  public HostedSavedPortForwardStore(SavedPortForwardRepository repository) {
    this.repository = repository;
  }

  @Override
  @Transactional(readOnly = true)
  public List<SavedPortForwardConfig> list(String owner) {
    return repository.findByOwnerOrderByIdAsc(owner).stream().map(this::toConfig).toList();
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<SavedPortForwardConfig> get(String owner, String name) {
    return repository.findByOwnerAndName(owner, name).map(this::toConfig);
  }

  @Override
  @Transactional
  public SavedPortForwardConfig save(String owner, SavedPortForwardConfig config) {
    if (repository.findByOwnerAndName(owner, config.name()).isPresent()) {
      throw new DuplicateNameException(owner, config.name());
    }
    try {
      repository.saveAndFlush(toEntity(owner, config));
    } catch (DataIntegrityViolationException e) {
      // Lost the check-then-insert race against the (owner, name) unique
      // constraint — same outcome as the pre-check.
      throw new DuplicateNameException(owner, config.name());
    }
    return config;
  }

  @Override
  @Transactional
  public boolean delete(String owner, String name) {
    return repository.deleteByOwnerAndName(owner, name) > 0;
  }

  private SavedPortForwardEntity toEntity(String owner, SavedPortForwardConfig config) {
    return new SavedPortForwardEntity(
        owner,
        config.name(),
        config.context(),
        config.kind(),
        config.namespace(),
        config.target(),
        config.remotePort(),
        config.localPort(),
        Instant.now());
  }

  private SavedPortForwardConfig toConfig(SavedPortForwardEntity entity) {
    return new SavedPortForwardConfig(
        entity.getName(),
        entity.getContext(),
        entity.getKind(),
        entity.getNamespace(),
        entity.getTarget(),
        entity.getRemotePort(),
        entity.getLocalPort());
  }
}
