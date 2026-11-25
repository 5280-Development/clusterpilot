package io.github.fifty280.cluster.pilot.cluster;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.fabric8.kubernetes.api.model.Config;
import io.fabric8.kubernetes.api.model.NamedCluster;
import io.fabric8.kubernetes.api.model.NamedContext;
import io.fabric8.kubernetes.client.internal.KubeConfigUtils;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * REQ-002.1/REQ-002.5 — local-mode {@link CredentialSource} backed by kubeconfig
 * files on disk ({@code $KUBECONFIG} or {@code ~/.kube/config}).
 *
 * <p>A colon-separated path spec merges files the way kubectl does: contexts
 * are merged in order (first file wins on name clashes) and the
 * {@code current-context} marker comes from the first file that defines one.
 * Missing/unparseable files are skipped so a stale {@code $KUBECONFIG} entry
 * never breaks context listing.
 *
 * <p>REQ-305.2 — when constructed with a saved-kubeconfigs dir (the
 * {@code ~/.clusterpilot/kubeconfigs/} layout {@code FileSavedKubeconfigStore}
 * writes: {@code manifest.json} = {@code {owner: [{name, source, addedAt,
 * file}]}} plus one managed copy per entry), the saved copies merge
 * <em>after</em> every ambient file under the same first-wins name-clash
 * rule — in manifest order — and {@code kubeconfig(name)} falls through to
 * the saved copies when no ambient file declares the context. Each context
 * a saved copy contributes is attributed to its manifest entry via {@link
 * ContextInfo#savedEntry} so the {@code /start} page can group them. A
 * saved copy's own {@code current-context} marker is deliberately ignored:
 * {@code current} names the ambient selection, and an uploaded file's
 * leftover marker must not badge a saved context as the current one.
 *
 * <p>The saved merge shares the ambient path's tolerance — a missing or
 * unparseable manifest reads as empty, a malformed manifest entry or a
 * corrupt/missing copy is skipped with a warning, and none of it ever
 * breaks context listing.
 */
public class FileSystemCredentialSource implements CredentialSource {

  private static final Logger log = LoggerFactory.getLogger(FileSystemCredentialSource.class);

  private static final String MANIFEST = "manifest.json";

  /**
   * Manifest reader mirroring {@code FileSavedKubeconfigStore}'s mapper:
   * fields written by a newer version are ignored. The copy only extracts
   * {@code name}/{@code file} into {@link ManifestEntry} — the entry's
   * {@code addedAt}/{@code source} are bookkeeping the merge never reads.
   */
  private static final ObjectMapper MAPPER =
      JsonMapper.builder()
          .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
          .build();

  private final List<Path> kubeconfigFiles;
  private final Path savedDir;

  public FileSystemCredentialSource(List<Path> kubeconfigFiles) {
    this(kubeconfigFiles, null);
  }

  /**
   * @param savedKubeconfigsDir the saved-kubeconfig store directory holding
   *     {@code manifest.json} + managed copies (REQ-305.2); {@code null}
   *     disables the saved merge
   */
  public FileSystemCredentialSource(List<Path> kubeconfigFiles, Path savedKubeconfigsDir) {
    this.kubeconfigFiles = List.copyOf(kubeconfigFiles);
    this.savedDir = savedKubeconfigsDir;
  }

  /**
   * Builds a source from a path spec such as {@code ~/.kube/config} or a
   * {@code $KUBECONFIG}-style path-separated list.
   */
  public static FileSystemCredentialSource fromPathSpec(String spec) {
    return fromPathSpec(spec, null);
  }

  /**
   * {@link #fromPathSpec(String)} that also merges saved kubeconfigs from
   * {@code savedKubeconfigsDir} (see {@link #FileSystemCredentialSource(List,
   * Path)}).
   */
  public static FileSystemCredentialSource fromPathSpec(String spec, Path savedKubeconfigsDir) {
    List<Path> paths = new ArrayList<>();
    if (spec != null) {
      for (String element : spec.split(java.io.File.pathSeparator)) {
        if (!element.isBlank()) {
          paths.add(expandHome(element.trim()));
        }
      }
    }
    return new FileSystemCredentialSource(paths, savedKubeconfigsDir);
  }

  /** Expands a leading {@code ~}/{@code ~/} to the user's home directory. */
  private static Path expandHome(String element) {
    if (element.equals("~")) {
      return Path.of(System.getProperty("user.home"));
    }
    if (element.startsWith("~/") || element.startsWith("~" + File.separator)) {
      return Path.of(System.getProperty("user.home"), element.substring(2));
    }
    return Path.of(element);
  }

  @Override
  public List<ContextInfo> contexts() {
    Map<String, NamedContext> contextsByName = new LinkedHashMap<>();
    Map<String, String> serverByCluster = new LinkedHashMap<>();
    Map<String, String> entryByContext = new LinkedHashMap<>();
    String currentContext = null;

    for (Path file : kubeconfigFiles) {
      Optional<Config> parsed = parse(file);
      if (parsed.isEmpty()) {
        continue;
      }
      Config config = parsed.get();
      for (NamedContext named : nullSafe(config.getContexts())) {
        contextsByName.putIfAbsent(named.getName(), named);
      }
      for (NamedCluster named : nullSafe(config.getClusters())) {
        if (named.getCluster() != null && named.getCluster().getServer() != null) {
          serverByCluster.putIfAbsent(named.getName(), named.getCluster().getServer());
        }
      }
      if (currentContext == null && config.getCurrentContext() != null) {
        currentContext = config.getCurrentContext();
      }
    }

    for (SavedRef ref : savedEntries()) {
      Optional<Config> parsed = parse(ref.copy());
      if (parsed.isEmpty()) {
        continue;
      }
      Config config = parsed.get();
      for (NamedContext named : nullSafe(config.getContexts())) {
        if (contextsByName.putIfAbsent(named.getName(), named) == null) {
          entryByContext.put(named.getName(), ref.entry());
        }
      }
      for (NamedCluster named : nullSafe(config.getClusters())) {
        if (named.getCluster() != null && named.getCluster().getServer() != null) {
          serverByCluster.putIfAbsent(named.getName(), named.getCluster().getServer());
        }
      }
      // Deliberately not read: config.getCurrentContext() — `current` names
      // the ambient kubeconfig's selection only (see class javadoc).
    }

    List<ContextInfo> result = new ArrayList<>();
    for (NamedContext named : contextsByName.values()) {
      String cluster = named.getContext() != null ? named.getContext().getCluster() : null;
      String server = cluster != null ? serverByCluster.get(cluster) : null;
      boolean isCurrent = named.getName().equals(currentContext);
      result.add(
          new ContextInfo(named.getName(), server, isCurrent, entryByContext.get(named.getName())));
    }
    return result;
  }

  @Override
  public Optional<byte[]> kubeconfig(String contextName) {
    for (Path file : kubeconfigFiles) {
      Optional<Config> parsed = parse(file);
      if (parsed.isEmpty()) {
        continue;
      }
      boolean contains = nullSafe(parsed.get().getContexts()).stream()
          .anyMatch(named -> contextName.equals(named.getName()));
      if (contains) {
        try {
          return Optional.of(Files.readAllBytes(file));
        } catch (IOException e) {
          log.warn("Unable to read kubeconfig {} for context {}", file, contextName, e);
          return Optional.empty();
        }
      }
    }
    for (SavedRef ref : savedEntries()) {
      Optional<Config> parsed = parse(ref.copy());
      if (parsed.isEmpty()) {
        continue;
      }
      boolean contains = nullSafe(parsed.get().getContexts()).stream()
          .anyMatch(named -> contextName.equals(named.getName()));
      if (contains) {
        try {
          return Optional.of(Files.readAllBytes(ref.copy()));
        } catch (IOException e) {
          log.warn(
              "Unable to read saved kubeconfig {} for context {}", ref.copy(), contextName, e);
          return Optional.empty();
        }
      }
    }
    return Optional.empty();
  }

  private Optional<Config> parse(Path file) {
    try {
      if (!Files.isRegularFile(file)) {
        return Optional.empty();
      }
      Config config = KubeConfigUtils.parseConfig(file.toFile());
      return Optional.ofNullable(config);
    } catch (Exception e) {
      log.warn("Skipping unparseable kubeconfig {}", file, e);
      return Optional.empty();
    }
  }

  /**
   * The saved-kubeconfig manifest's entries, resolved to their managed
   * copies, in document order across owners (local mode writes only the
   * synthetic {@code local} owner). Mirrors the tolerance of
   * {@code FileSavedKubeconfigStore#load}: a missing manifest reads as
   * empty, an unparseable document warns and reads as empty, and a
   * malformed record is skipped with a warning while its siblings still
   * load — none of it reaches the caller as a failure.
   */
  private List<SavedRef> savedEntries() {
    if (savedDir == null) {
      return List.of();
    }
    Path manifest = savedDir.resolve(MANIFEST);
    final JsonNode root;
    try {
      root = MAPPER.readTree(Files.readAllBytes(manifest));
    } catch (NoSuchFileException e) {
      return List.of();
    } catch (IOException | RuntimeException e) {
      log.warn(
          "saved-kubeconfig manifest {} is unreadable ({}); treating it as empty",
          manifest,
          e.toString());
      return List.of();
    }
    if (root == null || !root.isObject()) {
      return List.of();
    }
    List<SavedRef> entries = new ArrayList<>();
    root.properties()
        .forEach(
            field -> {
              JsonNode node = field.getValue();
              if (node == null || !node.isArray()) {
                return;
              }
              for (JsonNode element : node) {
                SavedRef ref = toSavedRef(element, manifest);
                if (ref != null) {
                  entries.add(ref);
                }
              }
            });
    return entries;
  }

  /**
   * Validates one manifest record and resolves its managed copy inside
   * {@link #savedDir}; {@code null} (after a warn) for a malformed record —
   * the same per-entry skip the store applies at load.
   */
  private SavedRef toSavedRef(JsonNode element, Path manifest) {
    try {
      ManifestEntry raw = MAPPER.treeToValue(element, ManifestEntry.class);
      if (raw == null) {
        log.warn("skipping null manifest entry in {}", manifest);
        return null;
      }
      String name = raw.name();
      if (name == null || name.isBlank()) {
        log.warn("skipping manifest entry with no name in {}", manifest);
        return null;
      }
      String file = raw.file() != null ? raw.file() : name + ".kubeconfig";
      if (!isManagedCopyName(file)) {
        log.warn(
            "skipping manifest entry '{}' in {} — not a managed copy name: {}",
            name,
            manifest,
            file);
        return null;
      }
      Path copy = savedDir.resolve(file).normalize();
      if (copy.getParent() == null || !copy.getParent().equals(savedDir.normalize())) {
        log.warn(
            "skipping manifest entry '{}' in {} — escapes the saved dir: {}",
            name,
            manifest,
            file);
        return null;
      }
      return new SavedRef(name, copy);
    } catch (JsonProcessingException | IllegalArgumentException e) {
      log.warn("skipping malformed manifest entry in {}: {}", manifest, e.toString());
      return null;
    }
  }

  /**
   * The managed-copy filename contract the store writes: a single
   * {@code .kubeconfig} filename — no separators, no {@code .}/{@code ..},
   * no {@code :} — which also excludes the reserved {@code manifest.json}
   * and {@code *.tmp} names. Hand-edited manifests are held to it before a
   * path ever resolves.
   */
  private static boolean isManagedCopyName(String file) {
    if (file.isBlank() || file.equals(".") || file.equals("..")) {
      return false;
    }
    return file.indexOf('/') < 0
        && file.indexOf('\\') < 0
        && file.indexOf(':') < 0
        && file.endsWith(".kubeconfig")
        && !file.equals(".kubeconfig")
        && !file.endsWith(".tmp");
  }

  /** A manifest entry resolved to its managed copy on disk. */
  private record SavedRef(String entry, Path copy) {}

  /**
   * The manifest-record fields this source reads out of the store's
   * {@code {name, source, addedAt, file}} shape — {@code source} and
   * {@code addedAt} are bookkeeping the merge never consumes.
   */
  private record ManifestEntry(String name, String file) {}

  private static <T> List<T> nullSafe(List<T> list) {
    return list == null ? List.of() : list;
  }
}
