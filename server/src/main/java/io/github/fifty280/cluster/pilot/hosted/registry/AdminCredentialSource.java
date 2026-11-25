package io.github.fifty280.cluster.pilot.hosted.registry;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.cluster.CredentialSource;
import io.github.fifty280.cluster.pilot.cluster.KubeconfigContexts;
import io.github.fifty280.cluster.pilot.hosted.HostedPrincipal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * REQ-014.5 / REQ-002.5 — the third {@link CredentialSource} leg: admin-managed
 * shared clusters, served through {@link VisibilityService}.
 *
 * <p>Every call is scoped to the current authenticated principal: contexts are
 * listed only from clusters the principal may see, and
 * {@link #kubeconfig(String)} refuses material for clusters the policy denies
 * (a denied context name is indistinguishable from an unknown one — no
 * existence leak). Kubeconfig plaintext exists only transiently; rows hold
 * ciphertext + nonce.
 */
@Component
@Profile("hosted")
public class AdminCredentialSource implements CredentialSource {

  private final AdminClusterRegistry registry;
  private final VisibilityService visibility;

  public AdminCredentialSource(AdminClusterRegistry registry, VisibilityService visibility) {
    this.registry = registry;
    this.visibility = visibility;
  }

  @Override
  public List<ContextInfo> contexts() {
    Optional<String> subject = HostedPrincipal.currentName();
    return subject
        .map(name -> contextsFor(name, HostedPrincipal.groupClaims()))
        .orElse(List.of());
  }

  /**
   * Contexts an explicitly named principal may see — the off-request-thread
   * form (WS authorization supplies the session's stored principal).
   */
  public List<ContextInfo> contextsFor(String subject, Set<String> groups) {
    Set<Long> visible = visibility.visibleClusterIds(subject, groups);
    Map<String, ContextInfo> byName = new LinkedHashMap<>();
    for (AdminClusterEntity entity : registry.list()) {
      if (!visible.contains(entity.getId())) {
        continue;
      }
      for (ContextInfo context : KubeconfigContexts.list(registry.decrypt(entity))) {
        byName.putIfAbsent(context.name(), context);
      }
    }
    return new ArrayList<>(byName.values());
  }

  @Override
  public Optional<byte[]> kubeconfig(String contextName) {
    Optional<String> subject = HostedPrincipal.currentName();
    if (subject.isEmpty()) {
      return Optional.empty();
    }
    Set<Long> visible = visibility.visibleClusterIds(subject.get(), HostedPrincipal.groupClaims());
    for (AdminClusterEntity entity : registry.list()) {
      if (!visible.contains(entity.getId())) {
        continue;
      }
      byte[] kubeconfig = registry.decrypt(entity);
      if (KubeconfigContexts.names(kubeconfig).contains(contextName)) {
        return Optional.of(kubeconfig);
      }
    }
    return Optional.empty();
  }
}
