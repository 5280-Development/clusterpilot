package io.github.fifty280.cluster.pilot.pf.saved;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * REQ-206.1 — all saved port-forward access is owner-scoped: queries always
 * carry the owning principal so a row can never be reached through a foreign
 * owner (the {@code UserKubeconfigRepository} convention).
 */
public interface SavedPortForwardRepository extends JpaRepository<SavedPortForwardEntity, Long> {

  /**
   * Insertion order is contracted by {@link SavedPortForwardStore#list} — the
   * {@code ORDER BY id} (an IDENTITY column, assigned at insert) makes it a
   * guarantee of the query rather than an accident of the storage engine.
   */
  List<SavedPortForwardEntity> findByOwnerOrderByIdAsc(String owner);

  Optional<SavedPortForwardEntity> findByOwnerAndName(String owner, String name);

  /** @return number of rows removed (0 or 1 — {@code (owner, name)} is unique) */
  long deleteByOwnerAndName(String owner, String name);
}
