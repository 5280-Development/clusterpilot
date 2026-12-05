package io.github.fifty280.cluster.pilot.kubeconfig.saved;

import io.github.fifty280.cluster.pilot.cluster.KubeconfigContexts;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * REQ-305.1 — local-mode {@link SavedKubeconfigStore}: uploaded kubeconfigs
 * become managed copies under {@code ~/.clusterpilot/kubeconfigs/}
 * ({@code clusterpilot.kubeconfigs-path}), one {@code <name>.kubeconfig} file per
 * entry plus a {@code manifest.json} holding {@code owner → [entries]} so the
 * manifest is owner-namespaced even though local mode only ever writes the
 * synthetic {@code LOCAL} owner.
 *
 * <p><b>On-disk contract.</b> {@code manifest.json} is a pretty-printed
 * {@code {owner: [{name, source, addedAt, file}]}} document; {@code file}
 * names the managed copy relative to the store dir (canonical:
 * {@code <name>.kubeconfig}). The manifest carries <b>metadata only</b> —
 * kubeconfig bytes are credential material, live solely in the copies, and
 * are never logged or serialized into the manifest. REQ-305.2's
 * {@code FileSystemCredentialSource} merge consumes this layout directly.
 *
 * <p><b>Owner-only permissions.</b> Copies are created
 * {@code rw-------} (0600) via {@link PosixFilePermissions} <i>at temp-file
 * creation</i> — before any bytes are written — so the content never exists
 * on disk under broader permissions; the mode is re-asserted after the move.
 * On non-POSIX filesystems (Windows default stores) {@code createFile}
 * rejects the attribute, the copy falls back to the filesystem's default
 * ACLs, and a debug log records the fallback — credential hygiene then
 * depends on the OS-level profile ACLs, which is documented behavior, not a
 * silent success.
 *
 * <p><b>Atomic writes.</b> Both the manifest and each copy are written the
 * same way: serialize to {@code <file>.tmp} in the same directory, then
 * {@code ATOMIC_MOVE} over the target — a crash mid-write can strand a temp
 * file but never a torn document (pattern copied from
 * {@code FileSavedPortForwardStore#persist}). A manifest failure after the
 * copy was written removes the orphaned copy best-effort.
 *
 * <p><b>Shared file namespace.</b> Copy filenames are flat in the store dir,
 * so a name is unique across the whole directory: {@code save} throws
 * {@link DuplicateNameException} when the name exists for this owner <i>or</i>
 * when its copy path is already claimed by another owner's entry — otherwise
 * a foreign save would silently overwrite the copy. {@code list}/{@code
 * get}/{@code content}/{@code delete} remain strictly owner-scoped.
 *
 * <p><b>Malformed tolerance.</b> A missing manifest reads as empty; an
 * unparseable one logs a warning and also reads as empty — the store never
 * fails to answer {@code list}/{@code get}/{@code content}/{@code delete},
 * and the next {@code save} overwrites the garbage with a valid document.
 * Malformation is tolerated <i>per entry</i>: a single record that fails
 * validation (e.g. a hostile {@code file} value) is skipped with a warning
 * while its siblings still load — blanking the whole document would orphan
 * the dropped entries' credential copies on disk. Unknown manifest fields
 * are ignored so a file written by a newer version still loads. An entry
 * whose copy file is missing still lists; its {@code content} reads empty.
 *
 * <p>All operations are {@code synchronized}: the manifest is the single
 * source of truth (read fresh on every call — saved entries are few and
 * writes are rare). Whole-document load&rarr;mutate&rarr;persist means
 * concurrent saves from <i>separate</i> store instances or JVMs lose writes
 * (last writer wins) — acceptable in local mode, where a single bean serves
 * a single user.
 */
@Component
@Profile("local")
public class FileSavedKubeconfigStore implements SavedKubeconfigStore {

  private static final Logger log = LoggerFactory.getLogger(FileSavedKubeconfigStore.class);

  private static final String MANIFEST = "manifest.json";

  private static final java.util.Set<java.nio.file.attribute.PosixFilePermission> OWNER_ONLY =
      PosixFilePermissions.fromString("rw-------");

  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          // java-time support is built into jackson-databind 3 — no module.
          .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
          // ISO-8601 strings in the manifest, not epoch numbers.
          .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
          .build();

  private final Path dir;
  private final Path manifest;

  public FileSavedKubeconfigStore(
      @Value("${clusterpilot.kubeconfigs-path:${user.home}/.clusterpilot/kubeconfigs}") Path dir) {
    dir = dir.toAbsolutePath().normalize();
    this.dir = dir;
    this.manifest = dir.resolve(MANIFEST);
  }

  @Override
  public synchronized List<SavedKubeconfigEntry> list(String owner) {
    checkOwner(owner);
    return List.copyOf(load().getOrDefault(owner, List.of()));
  }

  @Override
  public synchronized Optional<SavedKubeconfigEntry> get(String owner, String name) {
    checkOwner(owner);
    return load().getOrDefault(owner, List.of()).stream()
        .filter(e -> e.name().equals(name))
        .findFirst();
  }

  @Override
  public synchronized SavedKubeconfigEntry save(
      String owner, SavedKubeconfigEntry entry, byte[] kubeconfig) {
    checkOwner(owner);
    if (entry == null) {
      throw new IllegalArgumentException("entry must not be null");
    }
    // Reject malformed content before anything touches disk — a rejected
    // save leaves neither a copy nor a manifest entry behind.
    if (kubeconfig == null || !KubeconfigContexts.isParseable(kubeconfig)) {
      throw new IllegalArgumentException(
          "kubeconfig for '" + entry.name() + "' is not parseable or declares no contexts");
    }
    Map<String, List<SavedKubeconfigEntry>> all = load();
    if (all.getOrDefault(owner, List.of()).stream()
        .anyMatch(e -> e.name().equals(entry.name()))) {
      throw new DuplicateNameException(owner, entry.name());
    }
    // Flat copy filenames make the file namespace shared across owners —
    // another owner's entry pointing at the same path would be clobbered.
    // The compare is case-insensitive because the dominant dev filesystems
    // (APFS default, Windows) are: "web.kubeconfig" and "Web.kubeconfig" are
    // the same inode there, so a case-sensitive check would let the second
    // save silently overwrite the first entry's credential bytes. On
    // case-sensitive filesystems this is slightly conservative — acceptable,
    // and it keeps behavior uniform across platforms.
    boolean fileTaken =
        all.values().stream()
            .flatMap(List::stream)
            .anyMatch(e -> e.file().equalsIgnoreCase(entry.file()));
    if (fileTaken) {
      throw new DuplicateNameException(owner, entry.name());
    }
    Path copy = copyPath(entry);
    writeCopy(copy, kubeconfig);
    all.computeIfAbsent(owner, k -> new ArrayList<>()).add(entry);
    try {
      persist(all);
    } catch (RuntimeException e) {
      // Don't strand credential bytes the manifest doesn't know about.
      deleteQuietly(copy);
      throw e;
    }
    return entry;
  }

  @Override
  public synchronized Optional<byte[]> content(String owner, String name) {
    return get(owner, name).flatMap(e -> readCopy(copyPath(e)));
  }

  @Override
  public synchronized boolean delete(String owner, String name) {
    checkOwner(owner);
    Map<String, List<SavedKubeconfigEntry>> all = load();
    List<SavedKubeconfigEntry> mine = all.get(owner);
    if (mine == null) {
      return false;
    }
    SavedKubeconfigEntry doomed =
        mine.stream().filter(e -> e.name().equals(name)).findFirst().orElse(null);
    if (doomed == null) {
      return false;
    }
    // Remove the copy first: a crash then strands a manifest entry that
    // reads as content-empty (tolerated) rather than an untracked file
    // holding credential bytes. A removal *failure* (lock, read-only dir,
    // non-empty directory at the path) aborts before the manifest entry is
    // dropped — dropping it would orphan the credential file: still on disk,
    // tracked by nothing, undeletable and unreportable through the store.
    deleteCopyOrThrow(copyPath(doomed));
    mine.removeIf(e -> e.name().equals(name));
    if (mine.isEmpty()) {
      all.remove(owner);
    }
    persist(all);
    return true;
  }

  /**
   * Resolves {@code entry.file()} inside the store dir, re-verifying the
   * containment the record constructor enforces — defense in depth against a
   * store whose validation rules ever loosen.
   */
  private Path copyPath(SavedKubeconfigEntry entry) {
    String file = entry.file();
    // Re-validate the raw value at the sink: the manifest is writable state,
    // so a hand-edited file: must not be able to traverse out of the dir
    // even if the record's own checks are bypassed.
    if (file == null
        || file.isBlank()
        || file.equals(".")
        || file.contains("..")
        || file.indexOf('/') >= 0
        || file.indexOf('\\') >= 0) {
      throw new IllegalStateException(
          "manifest entry '" + entry.name() + "' carries an illegal filename: " + file);
    }
    Path resolved = dir.resolve(file).normalize();
    if (!resolved.getParent().equals(dir.normalize()) || resolved.getFileName() == null) {
      throw new IllegalStateException(
          "manifest entry '" + entry.name() + "' escapes the store dir: " + entry.file());
    }
    return resolved;
  }

  /**
   * Writes the kubeconfig copy atomically: temp file created 0600 (before
   * any bytes exist on disk), then moved over the target.
   */
  private void writeCopy(Path copy, byte[] kubeconfig) {
    Path tmp = copy.resolveSibling(copy.getFileName() + ".tmp");
    try {
      Files.createDirectories(dir);
      Files.deleteIfExists(tmp); // stale temp from an earlier crashed write
      try {
        Files.createFile(tmp, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
      } catch (UnsupportedOperationException e) {
        // Non-POSIX filesystem — documented fallback to default ACLs.
        log.debug(
            "filesystem for {} does not support POSIX permissions; "
                + "saved kubeconfig copy uses default permissions",
            copy);
        Files.createFile(tmp);
      }
      Files.write(tmp, kubeconfig);
      moveAtomically(tmp, copy);
      // Re-assert after the move in case the filesystem rewrote the mode.
      try {
        Files.setPosixFilePermissions(copy, OWNER_ONLY);
      } catch (UnsupportedOperationException ignored) {
        // Same non-POSIX fallback as above.
      }
    } catch (IOException e) {
      deleteQuietly(tmp);
      throw new UncheckedIOException("failed to write saved kubeconfig copy " + copy, e);
    }
  }

  private Optional<byte[]> readCopy(Path copy) {
    try {
      return Optional.of(Files.readAllBytes(copy));
    } catch (NoSuchFileException e) {
      return Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("failed to read saved kubeconfig copy " + copy, e);
    }
  }

  /**
   * Removes a managed copy, surfacing failure: the warn log is kept for the
   * operator and the {@link UncheckedIOException} reaches the caller so
   * {@code delete} can leave the manifest entry in place — the file then
   * stays tracked and the delete can be retried, instead of stranding
   * credential bytes nothing knows about.
   */
  private void deleteCopyOrThrow(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException e) {
      log.warn("could not remove {} — the file may be stranded; delete it manually", path, e);
      throw new UncheckedIOException(
          "could not remove saved kubeconfig copy "
              + path
              + " — its manifest entry was kept so the file remains tracked; retry or remove it manually",
          e);
    }
  }

  private void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException e) {
      log.warn("could not remove {} — the file may be stranded; delete it manually", path, e);
    }
  }

  /**
   * Owner names a manifest key today but is reserved to name path segments
   * in future layouts — reject anything that could not survive either use.
   */
  private static void checkOwner(String owner) {
    if (owner == null
        || owner.isBlank()
        || owner.equals(".")
        || owner.equals("..")
        || owner.indexOf('/') >= 0
        || owner.indexOf('\\') >= 0) {
      throw new IllegalArgumentException("illegal owner for the saved-kubeconfig store: " + owner);
    }
  }

  /**
   * Reads the whole manifest. Missing → empty; an unparseable document →
   * warn + empty; a <i>per-entry</i> failure (one record that fails
   * validation, e.g. a hand-edited {@code file: "../x"}) → warn + that entry
   * skipped — never an exception to the caller. Per-entry tolerance matters
   * here because each entry owns a credential copy on disk: blanking the
   * whole document over one bad record would orphan its siblings' copies —
   * still on disk, tracked by nothing.
   */
  private Map<String, List<SavedKubeconfigEntry>> load() {
    try {
      // Files.readAllBytes throws NoSuchFileException for a missing manifest —
      // a plain FileInputStream read would surface FileNotFoundException and
      // wrongly hit the warn path on every cold read.
      JsonNode root = MAPPER.readTree(Files.readAllBytes(manifest));
      if (root == null || !root.isObject()) {
        return new LinkedHashMap<>();
      }
      Map<String, List<SavedKubeconfigEntry>> copy = new LinkedHashMap<>();
      root.properties()
          .forEach(
              field -> {
                List<SavedKubeconfigEntry> entries = new ArrayList<>();
                JsonNode node = field.getValue();
                if (node != null && node.isArray()) {
                  for (JsonNode element : node) {
                    try {
                      // treeToValue runs the record's compact-constructor
                      // validation — a hostile file/name/source is rejected
                      // here, dropping only this entry.
                      SavedKubeconfigEntry converted =
                          MAPPER.treeToValue(element, SavedKubeconfigEntry.class);
                      if (converted == null) {
                        // Jackson short-circuits a JSON null element to a
                        // null result without throwing — adding it would
                        // poison the list and NPE every operation (incl.
                        // save, the self-heal path). Skip it like any
                        // other malformed entry.
                        log.warn(
                            "skipping null manifest entry for owner '{}' in {}",
                            field.getKey(),
                            manifest);
                        continue;
                      }
                      entries.add(converted);
                    } catch (JacksonException | IllegalArgumentException e) {
                      log.warn(
                          "skipping malformed manifest entry for owner '{}' in {}: {}",
                          field.getKey(),
                          manifest,
                          e.toString());
                    }
                  }
                }
                copy.put(field.getKey(), entries);
              });
      return copy;
    } catch (NoSuchFileException e) {
      return new LinkedHashMap<>();
    } catch (IOException | RuntimeException e) {
      log.warn(
          "saved-kubeconfig manifest {} is unreadable ({}); treating it as empty",
          manifest,
          e.toString());
      return new LinkedHashMap<>();
    }
  }

  /**
   * Writes {@code all} atomically: serialize to a sibling temp file, then
   * move over the target. A failure before the move leaves the previous
   * manifest intact.
   */
  private void persist(Map<String, List<SavedKubeconfigEntry>> all) {
    Path tmp = manifest.resolveSibling(manifest.getFileName() + ".tmp");
    try {
      Files.createDirectories(dir);
      Files.deleteIfExists(tmp); // stale temp from an earlier crashed write
      MAPPER.writer().withDefaultPrettyPrinter().writeValue(tmp.toFile(), all);
      moveAtomically(tmp, manifest);
    } catch (IOException e) {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw new UncheckedIOException(
          "failed to persist saved-kubeconfig manifest to " + manifest, e);
    }
  }

  private static void moveAtomically(Path tmp, Path target) throws IOException {
    try {
      Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (AtomicMoveNotSupportedException e) {
      // Filesystem can't move atomically — a plain replace still applies.
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }
}
