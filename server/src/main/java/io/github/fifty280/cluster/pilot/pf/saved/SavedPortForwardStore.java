package io.github.fifty280.cluster.pilot.pf.saved;

import java.util.List;
import java.util.Optional;

/**
 * REQ-206.1 — per-owner store of saved port-forward configurations. The
 * seam both persistence modes share: local mode persists to
 * {@code ~/.clusterpilot/portforwards.json} ({@link FileSavedPortForwardStore}),
 * hosted mode to owner-namespaced JPA rows
 * ({@link HostedSavedPortForwardStore}) — the same owner-scoping shape as the
 * credential vault.
 *
 * <p>Every operation takes an explicit {@code owner}: request-thread callers
 * pass {@code ConnectionOwnerResolver.current()} ({@code LOCAL} in local
 * mode, the authenticated principal in hosted); off-thread consumers carry
 * the owner captured at authorize time — the same convention
 * {@code ClusterConnectionManager} and {@code VaultCredentialSource} follow.
 * Names are unique <i>within</i> one owner's namespace: a config's
 * {@code context} field is data, not part of the key, so saved configs
 * outlive the connections they name.
 */
public interface SavedPortForwardStore {

  /** All configs owned by {@code owner}, insertion order; empty when none. */
  List<SavedPortForwardConfig> list(String owner);

  /** The named config owned by {@code owner}; empty for a miss — including a
   * name that exists only under a different owner. */
  Optional<SavedPortForwardConfig> get(String owner, String name);

  /**
   * Persists {@code config} under {@code (owner, config.name())}.
   *
   * @throws DuplicateNameException a config with this name already exists
   *     for this owner (a same-named record under a <i>different</i> owner is
   *     not a conflict)
   */
  SavedPortForwardConfig save(String owner, SavedPortForwardConfig config);

  /**
   * Removes the named config owned by {@code owner}.
   *
   * @return {@code true} when a record was removed; {@code false} for a miss —
   *     callers cannot distinguish "never existed" from "owned by someone
   *     else" (existence is not leaked across owners)
   */
  boolean delete(String owner, String name);

  /**
   * The save name is already taken within this owner's namespace. The REST
   * layer maps this to {@code 409 Conflict}.
   */
  final class DuplicateNameException extends RuntimeException {
    public DuplicateNameException(String owner, String name) {
      super("saved port-forward '" + name + "' already exists for owner '" + owner + "'");
    }
  }
}
