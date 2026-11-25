package io.github.fifty280.cluster.pilot.hosted;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.cluster.CredentialSource;
import io.github.fifty280.cluster.pilot.hosted.registry.AdminCredentialSource;
import io.github.fifty280.cluster.pilot.hosted.vault.VaultCredentialSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * REQ-014.2 — the hosted-mode {@link CredentialSource}: a composite over the
 * caller's personal vault ({@link VaultCredentialSource}) plus the
 * admin-managed shared clusters the caller is permitted to see
 * ({@link AdminCredentialSource}, via the visibility policy).
 *
 * <p>{@code ContextsController} and {@code ClusterConnectionManager} consume
 * this exactly as they consume the filesystem source — both legs are
 * principal-scoped internally, so the merge needs no principal knowledge.
 * On a context-name clash the personal vault wins (same first-wins rule the
 * filesystem source applies across kubeconfig files).
 */
@Component
@Profile("hosted")
@Primary
public class HostedCredentialSource implements CredentialSource {

  private final VaultCredentialSource vault;
  private final AdminCredentialSource admin;

  public HostedCredentialSource(VaultCredentialSource vault, AdminCredentialSource admin) {
    this.vault = vault;
    this.admin = admin;
  }

  @Override
  public List<ContextInfo> contexts() {
    Map<String, ContextInfo> byName = new LinkedHashMap<>();
    for (ContextInfo context : vault.contexts()) {
      byName.putIfAbsent(context.name(), context);
    }
    for (ContextInfo context : admin.contexts()) {
      byName.putIfAbsent(context.name(), context);
    }
    return new ArrayList<>(byName.values());
  }

  /**
   * The merged visible set for an explicitly named principal — personal vault
   * contexts plus permitted shared clusters (REQ-014.2/REQ-014.6). Used by
   * the WS authorizer, which holds the session's stored principal rather
   * than a {@code SecurityContext}.
   */
  public List<ContextInfo> contextsFor(String subject, Set<String> groups) {
    Map<String, ContextInfo> byName = new LinkedHashMap<>();
    for (ContextInfo context : vault.contextsFor(subject)) {
      byName.putIfAbsent(context.name(), context);
    }
    for (ContextInfo context : admin.contextsFor(subject, groups)) {
      byName.putIfAbsent(context.name(), context);
    }
    return new ArrayList<>(byName.values());
  }

  @Override
  public Optional<byte[]> kubeconfig(String contextName) {
    Optional<byte[]> material = vault.kubeconfig(contextName);
    return material.isPresent() ? material : admin.kubeconfig(contextName);
  }
}
