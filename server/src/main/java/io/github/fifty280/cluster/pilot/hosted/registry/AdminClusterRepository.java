package io.github.fifty280.cluster.pilot.hosted.registry;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Shared-cluster registry rows. Listing is always in creation order so
 * context merging is deterministic for every caller.
 */
public interface AdminClusterRepository extends JpaRepository<AdminClusterEntity, Long> {

  List<AdminClusterEntity> findAllByOrderByCreatedAtAscIdAsc();
}
