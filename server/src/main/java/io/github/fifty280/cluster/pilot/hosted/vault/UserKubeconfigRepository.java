package io.github.fifty280.cluster.pilot.hosted.vault;

import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * All vault access is owner-scoped: queries always carry the authenticated
 * principal name so a row can never be reached through a foreign owner.
 */
public interface UserKubeconfigRepository extends JpaRepository<UserKubeconfigEntity, Long> {

  List<UserKubeconfigEntity> findByOwner(String owner);

  Optional<UserKubeconfigEntity> findByIdAndOwner(long id, String owner);
}
