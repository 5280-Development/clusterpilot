package io.github.fifty280.cluster.pilot.api;

import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.cluster.KubeconfigContexts;
import io.github.fifty280.cluster.pilot.kubeconfig.saved.SavedKubeconfigEntry;
import io.github.fifty280.cluster.pilot.kubeconfig.saved.SavedKubeconfigStore;
import io.github.fifty280.cluster.pilot.kubeconfig.saved.SavedKubeconfigStore.DuplicateNameException;
import java.io.IOException;
import java.time.Instant;
import java.util.Comparator;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * REQ-305.3 — the local saved-kubeconfig REST surface (ConOps §3.4/D2):
 * {@code GET|POST|DELETE /api/kubeconfigs/saved[/{name}]} fronts the
 * per-owner {@link SavedKubeconfigStore} for the {@code /start} page.
 *
 * <ul>
 *   <li>{@code POST} (multipart {@code name} + {@code file}, the
 *       {@link KubeconfigsController} upload convention) validates and
 *       persists the managed copy → {@code 201} + the entry metadata. A
 *       kubeconfig declaring zero contexts is rejected ({@code 400}) before
 *       anything touches disk; a taken name → {@code 409}.
 *   <li>{@code GET} lists the caller's entries — insertion order by
 *       {@code addedAt}/{@code name}, matching the hosted listing's sort.
 *   <li>{@code DELETE /{name}} → {@code 204}, {@code 404} on a miss (a name
 *       owned by someone else reads the same — existence is not leaked).
 * </ul>
 *
 * <p><b>Wire shape.</b> Responses carry the same entry record the hosted
 * listing serves ({@link HostedSavedKubeconfigsController}):
 * {@code {name, source, addedAt, contexts[]}} — metadata only, never
 * kubeconfig bytes. The wire {@code source} is the private/shared badge the
 * {@code /start} client renders: every local entry is the caller's own
 * upload, so it is always {@code "private"} (there is no shared leg in
 * local mode). That is a different field than {@link
 * SavedKubeconfigEntry#source()}, which stays as the store's provenance
 * bookkeeping (the uploaded filename) in the manifest.
 *
 * <p><b>Mutation policy.</b> Saved kubeconfigs are per-owner app state, not
 * cluster mutations (REQ-210.1 adjudication — same as the saved
 * port-forward store) — no grant check. These routes sit outside
 * {@code /api/clusters/**}, so {@code MutationPolicyInterceptor} never
 * fires here anyway.
 *
 * <p>Local-mode only — under hosted this route is served read-only by
 * {@link HostedSavedKubeconfigsController} and uploads/deletes go through
 * the vault endpoints ({@link KubeconfigsController}).
 *
 * <p><b>Error mapping</b> (mirrors {@link SavedPortForwardsController}):
 * validation failures ({@link IllegalArgumentException} from the
 * {@link SavedKubeconfigEntry} contract or an unparseable upload), missing
 * or unreadable upload parts → {@code 400}; duplicate name → {@code 409}.
 * Error bodies describe the failure — they never echo uploaded content.
 */
@Tag(name = "Credentials", description = "Kubeconfigs, vault entries and credential sources")
@RestController
@RequestMapping("/api/kubeconfigs/saved")
@Profile("local")
public class SavedKubeconfigsController {

  /**
   * Wire {@code source} for every local saved entry — the caller's own
   * upload, i.e. the {@code private} leg of the uniform {@code /start}
   * badge ({@code 'private'|'shared'}).
   */
  private static final String PRIVATE = "private";

  private final SavedKubeconfigStore store;
  private final ConnectionOwnerResolver owners;

  public SavedKubeconfigsController(
      SavedKubeconfigStore store, ConnectionOwnerResolver owners) {
    this.store = store;
    this.owners = owners;
  }

  /**
   * A saved kubeconfig as the {@code /start} listing exposes it — the same
   * shape {@link HostedSavedKubeconfigsController} returns under hosted:
   * metadata only, never kubeconfig bytes.
   */
  public record SavedKubeconfigSummary(
      String name, String source, Instant addedAt, List<String> contexts) {}

  @Operation(
      summary = "List saved kubeconfigs",
      description =
          "The caller's managed copies — {name, source, addedAt,"
              + " contexts[]} metadata only. Local mode only.")
  @ApiResponse(responseCode = "200", description = "Saved-entry list")
  @GetMapping
  public List<SavedKubeconfigSummary> list() {
    String owner = owners.current();
    return store.list(owner).stream()
        .map(entry -> summary(entry, contextNames(store.content(owner, entry.name()))))
        .sorted(
            Comparator.comparing(SavedKubeconfigSummary::addedAt)
                .thenComparing(SavedKubeconfigSummary::name))
        .toList();
  }

  /**
   * Validates and persists the uploaded kubeconfig as a managed copy. Field
   * validation lives in the {@link SavedKubeconfigEntry} contract and the
   * store's content check — any rejection surfaces as a {@code 400}/{@code
   * 409} via the handlers below.
   */
  @Operation(
      summary = "Save a kubeconfig",
      description =
          "Validates and persists a managed copy under the caller."
              + " A kubeconfig with zero contexts is rejected before"
              + " anything touches disk.")
  @ApiResponses({
    @ApiResponse(responseCode = "201", description = "Stored — entry metadata"),
    @ApiResponse(responseCode = "400", description = "Missing/unreadable parts or unparseable kubeconfig — {\"error\": \"…\"}"),
    @ApiResponse(responseCode = "409", description = "Name already taken — {\"error\": \"…\"}")
  })
  @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<SavedKubeconfigSummary> upload(
      @RequestParam String name, @RequestParam("file") MultipartFile file) {
    byte[] bytes = readUpload(file);
    SavedKubeconfigEntry saved =
        store.save(
            owners.current(),
            new SavedKubeconfigEntry(name, provenance(file), Instant.now(), null),
            bytes);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(summary(saved, List.copyOf(KubeconfigContexts.names(bytes))));
  }

  @Operation(
      summary = "Delete a saved kubeconfig",
      description =
          "Removes the caller's entry; another owner's name also"
              + " returns 404 — existence is not leaked.")
  @ApiResponses({
    @ApiResponse(responseCode = "204", description = "Deleted"),
    @ApiResponse(responseCode = "404", description = "Unknown name — {\"error\": \"…\"}")
  })
  @DeleteMapping("/{name}")
  public ResponseEntity<?> delete(
      @Parameter(description = "Saved entry name") @PathVariable String name) {
    if (!store.delete(owners.current(), name)) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(Map.of("error", "unknown saved kubeconfig: " + name));
    }
    return ResponseEntity.noContent().build();
  }

  /**
   * Context names in file order — names only, never server/user material. A
   * missing managed copy (metadata outlives the copy) lists with an empty
   * context set, like a corrupt saved file does in the credential-source
   * listing.
   */
  private static SavedKubeconfigSummary summary(
      SavedKubeconfigEntry entry, List<String> contexts) {
    return new SavedKubeconfigSummary(entry.name(), PRIVATE, entry.addedAt(), contexts);
  }

  private static List<String> contextNames(Optional<byte[]> content) {
    return content
        .<List<String>>map(bytes -> List.copyOf(KubeconfigContexts.names(bytes)))
        .orElse(List.of());
  }

  /**
   * Store-provenance for the record's {@code source} field — the uploaded
   * file's name when the client supplied one ({@code "upload:<filename>"}),
   * {@code "upload"} otherwise. Bookkeeping for the manifest; the wire
   * {@code source} is always {@code "private"}.
   */
  private static String provenance(MultipartFile file) {
    String filename = file.getOriginalFilename();
    return filename == null || filename.isBlank() ? "upload" : "upload:" + filename;
  }

  /**
   * Upload bytes or a {@code 400}: a missing/empty part and a read failure
   * are client input problems, not server faults — and the message never
   * carries content.
   */
  private static byte[] readUpload(MultipartFile file) {
    if (file == null || file.isEmpty()) {
      throw new IllegalArgumentException("kubeconfig file is required");
    }
    try {
      return file.getBytes();
    } catch (IOException e) {
      throw new IllegalArgumentException("could not read uploaded kubeconfig file");
    }
  }

  @ExceptionHandler(IllegalArgumentException.class)
  ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
  }

  @ExceptionHandler(DuplicateNameException.class)
  ResponseEntity<Map<String, String>> nameConflict(DuplicateNameException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
  }
}
