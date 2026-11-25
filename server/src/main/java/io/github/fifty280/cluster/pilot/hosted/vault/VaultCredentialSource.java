package io.github.fifty280.cluster.pilot.hosted.vault;

import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.cluster.CredentialSource;
import io.github.fifty280.cluster.pilot.cluster.KubeconfigContexts;
import io.github.fifty280.cluster.pilot.hosted.HostedPrincipal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * REQ-014.3 / REQ-002.5 — hosted-mode {@link CredentialSource} backed by the
 * per-user encrypted vault. One of the three legs completing the
 * source-abstraction gate: {@code ClusterConnectionManager} consumes it
 * identically to the filesystem source.
 *
 * <p>Every operation is scoped to the current authenticated principal
 * ({@link HostedPrincipal}); another user's records are invisible. Kubeconfig
 * plaintext exists only transiently in memory — rows hold ciphertext + nonce —
 * and a record that fails GCM authentication propagates as an error rather
 * than yielding partial material.
 *
 * <p>The primary hosted source is {@code HostedCredentialSource}, the
 * composite merging this leg with the admin registry leg.
 */
@Component
@Profile("hosted")
public class VaultCredentialSource implements CredentialSource {

  private final UserKubeconfigRepository repository;
  private final CredentialVault vault;

  public VaultCredentialSource(UserKubeconfigRepository repository, CredentialVault vault) {
    this.repository = repository;
    this.vault = vault;
  }

  @Override
  public List<ContextInfo> contexts() {
    return HostedPrincipal.currentName()
        .map(this::contextsFor)
        .orElse(List.of());
  }

  /**
   * Contexts owned by an explicitly named principal — the off-request-thread
   * form (WS authorization resolves the session's stored principal rather
   * than a {@code SecurityContext}).
   */
  public List<ContextInfo> contextsFor(String owner) {
    if (owner == null) {
      return List.of();
    }
    Map<String, ContextInfo> byName = new LinkedHashMap<>();
    for (UserKubeconfigEntity entity : repository.findByOwner(owner)) {
      byte[] kubeconfig = decrypt(entity);
      for (ContextInfo context : KubeconfigContexts.list(kubeconfig)) {
        // First record wins on name clashes — same merging rule the
        // filesystem source uses across kubeconfig files.
        byName.putIfAbsent(context.name(), context);
      }
    }
    return new ArrayList<>(byName.values());
  }

  @Override
  public Optional<byte[]> kubeconfig(String contextName) {
    Optional<String> owner = HostedPrincipal.currentName();
    if (owner.isEmpty()) {
      return Optional.empty();
    }
    for (UserKubeconfigEntity entity : repository.findByOwner(owner.get())) {
      byte[] kubeconfig = decrypt(entity);
      if (KubeconfigContexts.names(kubeconfig).contains(contextName)) {
        return Optional.of(kubeconfig);
      }
    }
    return Optional.empty();
  }

  /** In-memory decrypt — the only place vault plaintext ever materializes. */
  private byte[] decrypt(UserKubeconfigEntity entity) {
    return vault.decrypt(entity.getNonce(), entity.getCiphertext());
  }
}
