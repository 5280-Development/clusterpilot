package io.github.fifty280.cluster.pilot.kubeconfig.saved;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * REQ-305.1 — one saved kubeconfig's manifest entry: the metadata a managed
 * copy under {@code ~/.clusterpilot/kubeconfigs/} is listed and addressed by
 * (ConOps §3.4/D2).
 *
 * <p>The record carries <b>no kubeconfig bytes</b> — only the coordinates of
 * the copy ({@link #file}) plus the bookkeeping the manifest persists. The
 * bytes live in the referenced file (read via
 * {@link SavedKubeconfigStore#content}) and never appear in the manifest, in
 * this record, or in logs.
 *
 * <p>The record is keyed by {@code (owner, name)} in the store; {@code file}
 * locates the managed copy relative to the store directory.
 *
 * @param name user-chosen label; unique within the store directory (the
 *     shared file namespace — see {@link FileSavedKubeconfigStore}), and
 *     constrained to a single URL path segment ({@link #NAME_PATTERN})
 *     because the REST surface addresses entries as
 *     {@code /api/kubeconfigs/saved/{name}} and the name derives the
 *     on-disk file
 * @param source where the kubeconfig came from (e.g. the uploaded file's
 *     name) — bookkeeping for the listing, never used to locate content
 * @param addedAt when the entry was saved
 * @param file managed-copy filename relative to the store dir; {@code null}
 *     normalizes to the canonical {@code <name>.kubeconfig}. Must be a
 *     single {@code .kubeconfig} filename (no separators, never {@code .}/
 *     {@code ..}, never the reserved manifest or temp names) — a
 *     hand-edited manifest can otherwise turn {@code content} reads into
 *     path traversal or serve the store's own bookkeeping files
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SavedKubeconfigEntry(String name, String source, Instant addedAt, String file) {

  /**
   * Legal {@code name} characters — same contract as
   * {@code SavedPortForwardConfig#NAME_PATTERN}: the name doubles as the
   * {@code /api/kubeconfigs/saved/{name}} path segment and derives the
   * managed copy's filename, so it must survive both addressings. A leading
   * alphanumeric (also excluding the {@code "."}/{@code ".."} segments
   * connectors and filesystems normalize away) followed by letters, digits,
   * {@code .}, {@code _}, {@code -}, or interior spaces; {@code /},
   * {@code \\}, {@code %}, {@code ?}, and {@code #} can never be addressed
   * and would break file addressing, so they are rejected up front.
   */
  static final Pattern NAME_PATTERN =
      Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._ -]*[A-Za-z0-9._-])?");

  /** Validation surface: rejects blank/URL-and-path-hostile coordinates. */
  public SavedKubeconfigEntry {
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("name must not be blank");
    }
    if (!NAME_PATTERN.matcher(name).matches()) {
      throw new IllegalArgumentException(
          "name must match " + NAME_PATTERN.pattern() + " (it is addressed via /{name}): " + name);
    }
    if (source == null || source.isBlank()) {
      throw new IllegalArgumentException("source must not be blank");
    }
    if (addedAt == null) {
      throw new IllegalArgumentException("addedAt must not be null");
    }
    if (file == null) {
      file = name + ".kubeconfig";
    } else if (!isPlainFilename(file)) {
      throw new IllegalArgumentException(
          "file must be a single filename inside the store dir: " + file);
    }
  }

  /**
   * {@code file} must resolve to a managed copy inside the store dir: no
   * separators, no {@code .}/{@code ..} segments, and — since every copy the
   * store writes is named {@code <name>.kubeconfig} — the {@code
   * .kubeconfig} suffix. The suffix rule additionally excludes the reserved
   * names the store itself uses ({@code manifest.json}, {@code *.tmp} temp
   * files), and {@code :} is rejected outright so a Windows drive-relative
   * or alternate-data-stream reference can never reach {@code copyPath}.
   * Applied both to caller-built records and to manifest content Jackson
   * materializes — a hand-edited manifest entry failing validation is
   * skipped at load, and the store additionally re-checks containment at
   * read/write time.
   */
  private static boolean isPlainFilename(String file) {
    if (file.isBlank() || file.equals(".") || file.equals("..")) {
      return false;
    }
    return file.indexOf('/') < 0
        && file.indexOf('\\') < 0
        && file.indexOf(':') < 0
        && file.endsWith(".kubeconfig")
        // The bare suffix is an empty stem — a manifest-only shape the
        // store never writes (copy names derive from NAME_PATTERN names,
        // which start alphanumeric) and a Unix-hidden file on disk.
        && !file.equals(".kubeconfig")
        && !file.endsWith(".tmp")
        && !file.equals("manifest.json");
  }
}
