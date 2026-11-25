package io.github.fifty280.cluster.pilot.kubeconfig.saved;

import java.util.List;
import java.util.Optional;

/**
 * REQ-305.1 — per-owner store of saved kubeconfigs: uploaded kubeconfig
 * documents persisted as managed copies the user can later connect through
 * (ConOps §3.4/D2). The persistence seam this phase's consumers share —
 * {@code FileSystemCredentialSource} merges the saved copies' contexts into
 * its listing (REQ-305.2) and the REST surface lists/saves/deletes metadata
 * (REQ-305.3).
 *
 * <p>Local mode persists to {@code ~/.clusterpilot/kubeconfigs/}
 * ({@link FileSavedKubeconfigStore}); the seam takes an explicit
 * {@code owner} on every operation — the same convention
 * {@code SavedPortForwardStore}, {@code ClusterConnectionManager}, and
 * {@code VaultCredentialSource} follow — so a hosted variant can back the
 * same interface with owner-namespaced rows. Local mode only ever writes
 * the synthetic {@code LOCAL} owner.
 *
 * <p>Kubeconfig bytes are credential material: entries and the manifest
 * carry metadata only, bytes travel exclusively through {@code save}/{@code
 * content}, and nothing in this seam logs them.
 */
public interface SavedKubeconfigStore {

  /** All entries owned by {@code owner}, insertion order; empty when none. */
  List<SavedKubeconfigEntry> list(String owner);

  /** The named entry owned by {@code owner}; empty for a miss — including a
   * name that exists only under a different owner. */
  Optional<SavedKubeconfigEntry> get(String owner, String name);

  /**
   * Persists {@code entry} under {@code (owner, entry.name())} with
   * {@code kubeconfig} as its managed copy.
   *
   * @param kubeconfig raw kubeconfig bytes; must parse as a kubeconfig
   *     declaring at least one context — malformed content is rejected
   *     before anything touches disk
   * @return the entry as persisted (its {@code file} reference resolved)
   * @throws IllegalArgumentException the bytes are not a parseable
   *     kubeconfig with at least one context
   * @throws DuplicateNameException an entry with this name already exists in
   *     the store's file namespace — for this owner <i>or</i>, in the file
   *     store, for any other (the directory's file names are shared; a
   *     cross-owner clash would clobber the existing copy)
   */
  SavedKubeconfigEntry save(String owner, SavedKubeconfigEntry entry, byte[] kubeconfig);

  /**
   * The managed copy's bytes for the named entry owned by {@code owner}.
   * Empty for a miss — including an entry that exists only under a different
   * owner, and an entry whose copy file has been lost (metadata outlives the
   * copy).
   */
  Optional<byte[]> content(String owner, String name);

  /**
   * Removes the named entry owned by {@code owner} along with its managed
   * copy.
   *
   * @return {@code true} when a record was removed; {@code false} for a
   *     miss — callers cannot distinguish "never existed" from "owned by
   *     someone else" (existence is not leaked across owners)
   */
  boolean delete(String owner, String name);

  /**
   * The save name is already taken in the store's file namespace. The REST
   * layer maps this to {@code 409 Conflict}.
   */
  final class DuplicateNameException extends RuntimeException {
    public DuplicateNameException(String owner, String name) {
      super("saved kubeconfig '" + name + "' already exists for owner '" + owner + "'");
    }
  }
}
