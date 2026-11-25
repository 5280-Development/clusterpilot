package io.github.fifty280.cluster.pilot.hosted.registry;

import io.github.fifty280.cluster.pilot.hosted.HostedModeProperties;
import io.github.fifty280.cluster.pilot.hosted.HostedPrincipal;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * REQ-014.2 — the per-principal visible-cluster set over the shared-cluster
 * registry.
 *
 * <p>A shared cluster is visible to a principal when:
 * <ul>
 *   <li>the principal is an admin (a {@code groups}/{@code roles} claim equals
 *       {@code clusterpilot.hosted.admin-role}), or
 *   <li>the cluster's access policy permits them
 *       ({@link AdminClusterRegistry#permits}).
 * </ul>
 *
 * <p>All entry points take the subject + group claims explicitly so they work
 * off the request thread — the WS handshake stores the {@code Authentication}
 * (see {@code HostedWsAuthHandshakeInterceptor#PRINCIPAL_ATTRIBUTE}), and
 * IMPL-hosted-authorization consumes {@link #visibleClusterIds} /
 * {@link #isAdmin} for API + WS scoping with the principal it already holds.
 */
@Service
@Profile("hosted")
public class VisibilityService {

  private final AdminClusterRegistry registry;
  private final String adminRole;

  public VisibilityService(AdminClusterRegistry registry, HostedModeProperties properties) {
    this.registry = registry;
    this.adminRole =
        StringUtils.hasText(properties.adminRole()) ? properties.adminRole() : "admin";
  }

  /** Whether these group/role memberships confer registry-admin rights. */
  public boolean isAdmin(Set<String> groups) {
    return groups != null && groups.contains(adminRole);
  }

  /** Whether the current request principal is a registry admin. */
  public boolean isAdmin() {
    return isAdmin(HostedPrincipal.groupClaims());
  }

  /**
   * Ids of the shared clusters visible to this principal — the contract
   * IMPL-hosted-authorization uses to scope API and WebSocket access.
   */
  public Set<Long> visibleClusterIds(String subject, Set<String> groups) {
    Set<Long> ids = new LinkedHashSet<>();
    if (subject == null) {
      return ids;
    }
    boolean admin = isAdmin(groups);
    for (AdminClusterEntity entity : registry.list()) {
      if (admin || registry.permits(entity, subject, groups)) {
        ids.add(entity.getId());
      }
    }
    return ids;
  }

  /** Whether this principal may see one specific shared cluster. */
  public boolean canSee(long clusterId, String subject, Set<String> groups) {
    if (subject == null) {
      return false;
    }
    if (isAdmin(groups)) {
      return registry.find(clusterId).isPresent();
    }
    return registry
        .find(clusterId)
        .map(entity -> registry.permits(entity, subject, groups))
        .orElse(false);
  }
}
