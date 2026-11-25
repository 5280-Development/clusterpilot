package io.github.fifty280.cluster.pilot.pf.saved;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.pf.saved.SavedPortForwardConfig.Kind;
import io.github.fifty280.cluster.pilot.pf.saved.SavedPortForwardStore.DuplicateNameException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * REQ-206.1 — local-mode saved port-forward store: a JSON file under
 * {@code ~/.clusterpilot/portforwards.json} keyed by owner. Covers the
 * persist/reload round-trip, duplicate-name conflicts, per-owner namespacing,
 * malformed-file tolerance (empty set + warn, never a crash), and write
 * atomicity (a failed write leaves the last good file intact).
 */
class FileSavedPortForwardStoreIT {

  private static final String LOCAL = ConnectionOwnerResolver.LOCAL;

  @TempDir Path dir;
  private Path storeFile;

  @BeforeEach
  void setUp() {
    storeFile = dir.resolve(".clusterpilot").resolve("portforwards.json");
  }

  private FileSavedPortForwardStore store() {
    return new FileSavedPortForwardStore(storeFile);
  }

  private static SavedPortForwardConfig config(String name, String context) {
    return new SavedPortForwardConfig(
        name, context, Kind.POD, "default", name + "-pod", 8080, 8080);
  }

  @Test
  void save_then_reload_round_trips() {
    SavedPortForwardConfig cfg =
        new SavedPortForwardConfig(
            "web", "kind-dev", Kind.SERVICE, "apps", "web-svc", 80, null);
    store().save(LOCAL, cfg);

    // A fresh instance reads the file — persistence, not an in-memory map.
    List<SavedPortForwardConfig> reloaded = store().list(LOCAL);
    assertThat(reloaded).containsExactly(cfg);
    assertThat(store().get(LOCAL, "web")).contains(cfg);
  }

  @Test
  void missing_file_yields_empty_store_without_touching_disk() {
    assertThat(store().list(LOCAL)).isEmpty();
    assertThat(store().get(LOCAL, "ghost")).isEmpty();
    assertThat(store().delete(LOCAL, "ghost")).isFalse();
    assertThat(storeFile)
        .as("reads must not materialize the store file or its parent dir")
        .doesNotExist();
  }

  @Test
  void save_with_duplicate_name_throws_conflict() {
    store().save(LOCAL, config("web", "ctx-a"));

    assertThatThrownBy(() -> store().save(LOCAL, config("web", "ctx-b")))
        .isInstanceOf(DuplicateNameException.class)
        .hasMessageContaining("web");

    assertThat(store().list(LOCAL))
        .as("the conflicting save must not overwrite the original")
        .containsExactly(config("web", "ctx-a"));
  }

  @Test
  void configs_are_namespaced_per_owner() {
    store().save(LOCAL, config("web", "ctx-a"));
    store().save("other-owner", config("web", "ctx-b"));

    assertThat(store().list(LOCAL)).containsExactly(config("web", "ctx-a"));
    assertThat(store().list("other-owner")).containsExactly(config("web", "ctx-b"));
    assertThat(store().get("third-owner", "web")).isEmpty();
    assertThat(store().delete("third-owner", "web")).isFalse();
    assertThat(store().list(LOCAL))
        .as("a foreign-owner delete must not disturb the record")
        .hasSize(1);
  }

  @Test
  void delete_removes_only_the_named_config_and_persists() {
    store().save(LOCAL, config("web", "ctx"));
    store().save(LOCAL, config("db", "ctx"));

    assertThat(store().delete(LOCAL, "web")).isTrue();
    assertThat(store().delete(LOCAL, "web")).isFalse();

    assertThat(store().list(LOCAL)).containsExactly(config("db", "ctx"));
  }

  @Test
  void malformed_file_yields_empty_store_and_recovers_on_next_write() throws Exception {
    Files.createDirectories(storeFile.getParent());
    Files.writeString(storeFile, "{ this is not json [");

    assertThat(store().list(LOCAL))
        .as("a corrupt store file reads as empty — never a crash")
        .isEmpty();
    assertThat(store().get(LOCAL, "web")).isEmpty();

    // The store must recover: the next save overwrites the garbage and a
    // fresh instance reads it back.
    store().save(LOCAL, config("web", "ctx"));
    assertThat(store().list(LOCAL)).containsExactly(config("web", "ctx"));
  }

  @Test
  void null_owner_entry_in_file_yields_empty_store_and_recovers() throws Exception {
    // Structurally-valid JSON whose value is null must be tolerated the same
    // as unparseable garbage: empty + warn, never a crash — and the next
    // save must self-heal the file.
    Files.createDirectories(storeFile.getParent());
    Files.writeString(storeFile, "{\"alice\": null}");

    assertThat(store().list("alice"))
        .as("a null owner entry reads as empty — never a crash")
        .isEmpty();
    assertThat(store().get("alice", "web")).isEmpty();
    assertThat(store().delete("alice", "web")).isFalse();

    store().save("alice", config("web", "ctx"));
    assertThat(store().list("alice")).containsExactly(config("web", "ctx"));
  }

  @Test
  void null_config_in_file_yields_empty_store_and_recovers() throws Exception {
    Files.createDirectories(storeFile.getParent());
    Files.writeString(storeFile, "{\"alice\": [null]}");

    assertThat(store().list("alice"))
        .as("a null element in an owner's list reads as empty — never a crash")
        .isEmpty();
    assertThat(store().get("alice", "web")).isEmpty();
    assertThat(store().delete("alice", "web")).isFalse();

    store().save("alice", config("web", "ctx"));
    assertThat(store().list("alice")).containsExactly(config("web", "ctx"));
  }

  @Test
  void failed_write_leaves_the_last_good_file_intact() throws Exception {
    store().save(LOCAL, config("web", "ctx"));
    String before = Files.readString(storeFile);

    // Occupy the temp-file slot with a non-empty directory: the write
    // fails before the move, and the real file must be untouched.
    Path tmp = Path.of(storeFile + ".tmp");
    Files.createDirectories(tmp);
    Files.writeString(tmp.resolve("occupant"), "x");

    assertThatThrownBy(() -> store().save(LOCAL, config("db", "ctx")))
        .isInstanceOf(UncheckedIOException.class);

    assertThat(Files.readString(storeFile)).isEqualTo(before);
    assertThat(store().list(LOCAL))
        .as("a torn write must not corrupt the existing store")
        .containsExactly(config("web", "ctx"));

    // And once the obstruction is gone, writes proceed normally.
    Files.delete(tmp.resolve("occupant"));
    Files.delete(tmp);
    store().save(LOCAL, config("db", "ctx"));
    assertThat(store().list(LOCAL)).hasSize(2);
  }

  @Test
  void successful_write_leaves_no_temp_file() throws Exception {
    store().save(LOCAL, config("web", "ctx"));

    try (var entries = Files.list(storeFile.getParent())) {
      assertThat(entries.map(p -> p.getFileName().toString()))
          .containsExactly("portforwards.json");
    }
  }

  @Test
  void config_record_validates_its_fields() {
    assertThatThrownBy(
            () ->
                new SavedPortForwardConfig(
                    " ", "ctx", Kind.POD, "ns", "t", 8080, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new SavedPortForwardConfig(
                    "n", "ctx", Kind.POD, "ns", "t", 0, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new SavedPortForwardConfig(
                    "n", "ctx", Kind.POD, "ns", "t", 8080, 70000))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new SavedPortForwardConfig(
                    "n", null, Kind.POD, "ns", "t", 8080, null))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
