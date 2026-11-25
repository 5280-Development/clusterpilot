package io.github.fifty280.cluster.pilot.pf.saved;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.fifty280.cluster.pilot.hosted.MockOidcServer;
import io.github.fifty280.cluster.pilot.pf.saved.SavedPortForwardConfig.Kind;
import io.github.fifty280.cluster.pilot.pf.saved.SavedPortForwardStore.DuplicateNameException;
import java.util.Base64;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * REQ-206.1 — hosted-mode saved port-forward store: per-user owner-namespaced
 * JPA storage, the same owner-scoping seam as the credential vault
 * ({@code UserKubeconfigRepository}). Two principals ({@code user-a},
 * {@code user-b}) prove structural isolation: lists, gets, and deletes are
 * scoped to the caller's owner and a name collides only within one owner's
 * namespace.
 */
@SpringBootTest
@ActiveProfiles("hosted")
class HostedSavedPortForwardStoreIT {

  private static final String USER_A = "user-a";
  private static final String USER_B = "user-b";

  private static MockOidcServer oidc;

  @DynamicPropertySource
  static void hostedProperties(DynamicPropertyRegistry registry) {
    oidc = MockOidcServer.start();
    registry.add("clusterpilot.hosted.issuer-uri", oidc::issuer);
    registry.add("clusterpilot.hosted.client-id", () -> MockOidcServer.CLIENT_ID);
    registry.add("clusterpilot.hosted.client-secret", () -> "test-secret");
    registry.add("clusterpilot.hosted.audience", () -> MockOidcServer.CLIENT_ID);
    registry.add("clusterpilot.hosted.allowed-origins", () -> "http://localhost:4200");
    registry.add(
        "clusterpilot.hosted.vault.key",
        () -> Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes()));
    registry.add(
        "spring.datasource.url",
        () -> "jdbc:h2:mem:saved-pf-it-" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
  }

  @AfterAll
  static void stopOidc() {
    if (oidc != null) {
      oidc.shutdown();
    }
  }

  @Autowired SavedPortForwardStore store;
  @Autowired JdbcTemplate jdbc;

  @BeforeEach
  void clean() {
    jdbc.update("DELETE FROM saved_port_forwards");
  }

  private static SavedPortForwardConfig config(String name, String context) {
    return new SavedPortForwardConfig(
        name, context, Kind.SERVICE, "apps", name + "-svc", 8080, null);
  }

  @Test
  void hosted_profile_wires_the_jpa_backed_store() {
    assertThat(store).isInstanceOf(HostedSavedPortForwardStore.class);
  }

  @Test
  void save_get_list_delete_round_trip() {
    SavedPortForwardConfig cfg = config("web", "ctx-a");
    store.save(USER_A, cfg);

    assertThat(store.get(USER_A, "web")).contains(cfg);
    assertThat(store.list(USER_A)).containsExactly(cfg);

    assertThat(store.delete(USER_A, "web")).isTrue();
    assertThat(store.delete(USER_A, "web")).isFalse();
    assertThat(store.list(USER_A)).isEmpty();
  }

  @Test
  void users_a_and_b_are_isolated() {
    store.save(USER_A, config("web", "ctx-a"));

    assertThat(store.list(USER_B))
        .as("user B sees none of A's saved forwards")
        .isEmpty();
    assertThat(store.get(USER_B, "web")).isEmpty();

    // The same name is only unique within an owner's namespace.
    store.save(USER_B, config("web", "ctx-b"));
    assertThat(store.get(USER_B, "web")).contains(config("web", "ctx-b"));
    assertThat(store.get(USER_A, "web"))
        .as("B's record must not overwrite A's")
        .contains(config("web", "ctx-a"));
  }

  @Test
  void cross_owner_get_and_delete_miss() {
    store.save(USER_A, config("web", "ctx-a"));

    assertThat(store.delete(USER_B, "web"))
        .as("B cannot delete A's record — existence is not leaked")
        .isFalse();
    assertThat(store.get(USER_A, "web")).contains(config("web", "ctx-a"));
  }

  @Test
  void save_with_duplicate_name_throws_conflict() {
    store.save(USER_A, config("web", "ctx-a"));

    assertThatThrownBy(() -> store.save(USER_A, config("web", "ctx-b")))
        .isInstanceOf(DuplicateNameException.class);

    assertThat(store.list(USER_A)).hasSize(1);
  }

  @Test
  void list_returns_configs_in_insertion_order() {
    // The interface contracts insertion order; names are chosen so that
    // alphabetical order would catch an ORDER BY name regression.
    store.save(USER_A, config("zeta", "ctx-a"));
    store.save(USER_A, config("alpha", "ctx-b"));

    assertThat(store.list(USER_A).stream().map(SavedPortForwardConfig::name))
        .containsExactly("zeta", "alpha");
  }

  @Test
  void stored_row_carries_no_credential_material() {
    store.save(
        USER_A,
        new SavedPortForwardConfig(
            "db", "ctx-a", Kind.POD, "data", "pg-0", 5432, 15432));

    var row =
        jdbc.queryForMap(
            "SELECT owner, name, context, kind, namespace, target,"
                + " remote_port, local_port FROM saved_port_forwards");
    assertThat(row)
        .containsEntry("owner", USER_A)
        .containsEntry("name", "db")
        .containsEntry("context", "ctx-a")
        .containsEntry("namespace", "data")
        .containsEntry("target", "pg-0")
        .containsEntry("remote_port", 5432)
        .containsEntry("local_port", 15432);
    assertThat(row.get("kind").toString()).isEqualToIgnoringCase("pod");
  }
}
