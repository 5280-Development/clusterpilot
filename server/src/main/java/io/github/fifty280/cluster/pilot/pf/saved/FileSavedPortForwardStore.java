package io.github.fifty280.cluster.pilot.pf.saved;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * REQ-206.1 — local-mode {@link SavedPortForwardStore}: a JSON file at
 * {@code ~/.clusterpilot/portforwards.json} ({@code clusterpilot.portforwards-path}),
 * {@code owner → [configs]} so the file is owner-namespaced even though
 * local mode only ever writes the synthetic {@code LOCAL} owner.
 *
 * <p><b>Atomic writes.</b> Every mutation rewrites the whole file: serialize
 * to {@code <file>.tmp} in the same directory, then {@code ATOMIC_MOVE} over
 * the target — a crash mid-write can strand a temp file but never a torn
 * {@code portforwards.json}. The parent dir is created on first write.
 *
 * <p><b>Malformed tolerance.</b> A missing file reads as empty; an
 * unparseable one logs a warning and also reads as empty — the store never
 * fails to answer {@code list}/{@code get}/{@code delete}, and the next
 * {@code save} overwrites the garbage with a valid document. Unknown fields
 * are ignored so a file written by a newer version still loads.
 *
 * <p>All operations are {@code synchronized}: the file is the single source
 * of truth (read fresh on every call — saved configs are few and writes are
 * rare), which keeps separate store instances and concurrent callers
 * consistent without a cache to invalidate. Whole-file
 * load&rarr;mutate&rarr;persist means concurrent saves from <i>separate</i>
 * store instances or JVMs lose writes (last writer wins) — acceptable in
 * local mode, where a single bean serves a single user.
 */
@Component
@Profile("local")
public class FileSavedPortForwardStore implements SavedPortForwardStore {

  private static final Logger log = LoggerFactory.getLogger(FileSavedPortForwardStore.class);

  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
          .build();

  private static final TypeReference<Map<String, List<SavedPortForwardConfig>>> FILE_SHAPE =
      new TypeReference<>() {};

  private final Path file;

  public FileSavedPortForwardStore(
      @Value("${clusterpilot.portforwards-path:${user.home}/.clusterpilot/portforwards.json}")
          Path file) {
    this.file = file;
  }

  @Override
  public synchronized List<SavedPortForwardConfig> list(String owner) {
    return List.copyOf(load().getOrDefault(owner, List.of()));
  }

  @Override
  public synchronized Optional<SavedPortForwardConfig> get(String owner, String name) {
    return load().getOrDefault(owner, List.of()).stream()
        .filter(c -> c.name().equals(name))
        .findFirst();
  }

  @Override
  public synchronized SavedPortForwardConfig save(String owner, SavedPortForwardConfig config) {
    Map<String, List<SavedPortForwardConfig>> all = load();
    List<SavedPortForwardConfig> mine =
        all.computeIfAbsent(owner, k -> new ArrayList<>());
    if (mine.stream().anyMatch(c -> c.name().equals(config.name()))) {
      throw new DuplicateNameException(owner, config.name());
    }
    mine.add(config);
    persist(all);
    return config;
  }

  @Override
  public synchronized boolean delete(String owner, String name) {
    Map<String, List<SavedPortForwardConfig>> all = load();
    List<SavedPortForwardConfig> mine = all.get(owner);
    if (mine == null || !mine.removeIf(c -> c.name().equals(name))) {
      return false;
    }
    if (mine.isEmpty()) {
      all.remove(owner);
    }
    persist(all);
    return true;
  }

  /**
   * Reads the whole store file. Missing → empty; malformed → warn + empty —
   * never an exception to the caller.
   */
  private Map<String, List<SavedPortForwardConfig>> load() {
    if (!Files.exists(file)) {
      return new LinkedHashMap<>();
    }
    try {
      Map<String, List<SavedPortForwardConfig>> all =
          MAPPER.readValue(file.toFile(), FILE_SHAPE);
      if (all == null) {
        return new LinkedHashMap<>();
      }
      // Mutable copy — save/delete mutate before persisting. List.copyOf
      // rejects a null owner entry ({"alice": null}) and null elements
      // ({"alice": [null]}) — structurally-valid-but-poisoned content is
      // malformed, handled by the catch below like any other bad file.
      Map<String, List<SavedPortForwardConfig>> copy = new LinkedHashMap<>();
      all.forEach(
          (owner, configs) -> copy.put(owner, new ArrayList<>(List.copyOf(configs))));
      return copy;
    } catch (RuntimeException e) {
      log.warn(
          "saved port-forward store {} is unreadable ({}); treating it as empty",
          file,
          e.toString());
      return new LinkedHashMap<>();
    }
  }

  /**
   * Writes {@code all} atomically: serialize to a sibling temp file, then
   * move over the target. A failure before the move leaves the previous file
   * intact.
   */
  private void persist(Map<String, List<SavedPortForwardConfig>> all) {
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    try {
      Path parent = file.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.deleteIfExists(tmp); // stale temp from an earlier crashed write
      MAPPER.writer().withDefaultPrettyPrinter().writeValue(tmp.toFile(), all);
      try {
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException e) {
        // Filesystem can't move atomically — a plain replace still applies.
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException e) {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw new UncheckedIOException("failed to persist saved port-forwards to " + file, e);
    }
  }
}
