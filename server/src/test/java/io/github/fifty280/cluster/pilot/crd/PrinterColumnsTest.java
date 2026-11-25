package io.github.fifty280.cluster.pilot.crd;

import static io.github.fifty280.cluster.pilot.crd.CrdFixtures.clusterScopedCrd;
import static io.github.fifty280.cluster.pilot.crd.CrdFixtures.widgetCr;
import static io.github.fifty280.cluster.pilot.crd.CrdFixtures.widgetCrd;
import static io.github.fifty280.cluster.pilot.crd.CrdFixtures.widgetCrdWithColumns;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.fifty280.cluster.pilot.resource.KindRegistry;
import io.github.fifty280.cluster.pilot.resource.KindRegistry.KindDef;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.CellType;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.CellValue;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.ColumnDef;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.Row;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * REQ-104.2 — {@code additionalPrinterColumns} JSON-path → column extraction
 * on a dynamic {@link KindDef}; name/namespace/age fallback when a CRD carries
 * none. Exercised through {@link KindRegistry#registerDynamic} so the KindDef
 * wiring (columns + extractors over a {@link GenericKubernetesResource}) is
 * covered end to end without a cluster.
 */
class PrinterColumnsTest {

  private final KindRegistry registry = new KindRegistry();

  @Test
  void printer_columns_become_kinddef_columns() {
    KindDef def = registry.registerDynamic(widgetCrdWithColumns()).orElseThrow();

    assertThat(def.kind()).isEqualTo("widgets.example.com");
    assertThat(def.kindName()).isEqualTo("Widget");
    assertThat(def.type()).isEqualTo(GenericKubernetesResource.class);
    assertThat(def.namespaced()).isTrue();
    assertThat(def.rdc()).isNotNull();
    assertThat(def.rdc().getGroup()).isEqualTo("example.com");
    assertThat(def.rdc().getVersion()).isEqualTo("v1");
    assertThat(def.rdc().getPlural()).isEqualTo("widgets");

    // Registry framing columns wrap the extracted printer columns.
    assertThat(def.columns().stream().map(ColumnDef::key).toList())
        .containsExactly(
            "kind", "name", "namespace", "replicas", "phase", "ready", "since", "age");
    assertThat(def.columns().stream().map(ColumnDef::type).toList())
        .containsExactly(
            CellType.TEXT, CellType.TEXT, CellType.TEXT, CellType.NUMBER, CellType.TEXT,
            CellType.TEXT, CellType.AGE, CellType.AGE);
    assertThat(def.columns().stream().map(ColumnDef::label).toList())
        .contains("Replicas", "Phase", "Ready", "Since");
  }

  @Test
  void extracted_values_render_typed_cells() {
    KindDef def = registry.registerDynamic(widgetCrdWithColumns()).orElseThrow();

    Row row = def.toRow("ctx", widgetCr("w-1", "team-a"));

    assertThat(row.context()).isEqualTo("ctx");
    assertThat(row.name()).isEqualTo("w-1");
    assertThat(row.namespace()).isEqualTo("team-a");
    assertThat(row.cells().get("replicas"))
        .isEqualTo(new CellValue(CellType.NUMBER, 3L, "3"));
    assertThat(row.cells().get("phase"))
        .isEqualTo(new CellValue(CellType.TEXT, "Active", "Active"));
    assertThat(row.cells().get("ready"))
        .isEqualTo(new CellValue(CellType.TEXT, "true", "true"));
    CellValue since = row.cells().get("since");
    assertThat(since.type()).isEqualTo(CellType.AGE);
    assertThat(since.value())
        .isEqualTo(Instant.parse("2026-11-14T10:05:00Z").toEpochMilli());
  }

  @Test
  void missing_json_path_yields_empty_typed_cell() {
    KindDef def = registry.registerDynamic(widgetCrdWithColumns()).orElseThrow();
    GenericKubernetesResource bare = widgetCr("w-2", "default");
    bare.setAdditionalProperties(new LinkedHashMap<>()); // no spec/status at all

    Row row = def.toRow("ctx", bare);

    assertThat(row.cells().get("replicas"))
        .isEqualTo(new CellValue(CellType.NUMBER, null, ""));
    assertThat(row.cells().get("phase")).isEqualTo(new CellValue(CellType.TEXT, null, ""));
    assertThat(row.cells().get("since")).isEqualTo(new CellValue(CellType.AGE, null, ""));
    // framing columns still resolve against metadata
    assertThat(row.cells().get("name").value()).isEqualTo("w-2");
    assertThat(row.cells().get("namespace").value()).isEqualTo("default");
  }

  @Test
  void array_index_json_path_resolves_into_lists() {
    CustomResourceDefinition crd =
        CrdFixtures.crd(
            "dbs",
            "db",
            "Db",
            "example.com",
            "Namespaced",
            new io.fabric8.kubernetes.api.model.apiextensions.v1
                    .CustomResourceDefinitionVersionBuilder()
                .withName("v1")
                .withServed(true)
                .withStorage(true)
                .withAdditionalPrinterColumns(
                    new io.fabric8.kubernetes.api.model.apiextensions.v1
                            .CustomResourceColumnDefinitionBuilder()
                        .withName("Image")
                        .withType("string")
                        .withJsonPath(".spec.containers[0].image")
                        .build())
                .build());
    KindDef def = registry.registerDynamic(crd).orElseThrow();

    GenericKubernetesResource cr = widgetCr("db-1", "default");
    Map<String, Object> props = new LinkedHashMap<>();
    props.put(
        "spec",
        Map.of(
            "containers",
            java.util.List.of(Map.of("image", "postgres:16"), Map.of("image", "sidecar:1"))));
    cr.setAdditionalProperties(props);

    Row row = def.toRow("ctx", cr);
    assertThat(row.cells().get("image"))
        .isEqualTo(new CellValue(CellType.TEXT, "postgres:16", "postgres:16"));
  }

  @Test
  void oversized_index_json_path_yields_empty_cell() {
    // FIX-review-crd-discovery I5 — an [n] index beyond int range must not
    // throw NumberFormatException out of eval (it 500'd the whole table
    // endpoint for the kind); the cell is simply empty.
    GenericKubernetesResource cr = widgetCr("w-3", "default");
    Map<String, Object> props = new LinkedHashMap<>();
    props.put("spec", Map.of("items", java.util.List.of("a", "b", "c")));
    cr.setAdditionalProperties(props);

    assertThat(PrinterColumns.eval(cr, ".spec.items[1]")).isEqualTo("b"); // sanity
    assertThat(PrinterColumns.eval(cr, ".spec.items[2147483648]")).isNull();
    assertThat(PrinterColumns.eval(cr, ".spec.items[99999999999]")).isNull();
    assertThat(PrinterColumns.eval(cr, ".spec.items[0][99999999999]")).isNull();
  }

  @Test
  void deregister_repoints_shared_aliases_to_surviving_group() {
    // FIX-review-crd-discovery minor 1 — two groups legitimately ship the same
    // plural. When the alias-holder's def is deregistered, a survivor must
    // re-claim the bare plural/singular/kind spellings rather than leaving
    // them dangling.
    registry
        .registerDynamic(
            CrdFixtures.crd(
                "widgets", "widget", "Widget", "example.com", "Namespaced",
                CrdFixtures.version("v1")))
        .orElseThrow();
    KindDef other =
        registry
            .registerDynamic(
                CrdFixtures.crd(
                    "widgets", "widget", "Widget", "other.com", "Namespaced",
                    CrdFixtures.version("v1")))
            .orElseThrow();

    // First registration claims the shared spellings.
    assertThat(registry.resolve("widgets").orElseThrow().kind())
        .isEqualTo("widgets.example.com");

    assertThat(registry.deregister("widgets.example.com")).isTrue();

    assertThat(registry.resolve("widgets.example.com")).isEmpty();
    assertThat(registry.resolve("widgets")).containsSame(other);
    assertThat(registry.resolve("widget")).containsSame(other);
    assertThat(registry.resolve("Widget")).containsSame(other);
  }

  @Test
  void crd_without_printer_columns_gets_framing_fallback() {
    KindDef namespaced = registry.registerDynamic(widgetCrd()).orElseThrow();
    assertThat(namespaced.columns().stream().map(ColumnDef::key).toList())
        .containsExactly("kind", "name", "namespace", "age");

    KindDef clusterScoped = registry.registerDynamic(clusterScopedCrd()).orElseThrow();
    assertThat(clusterScoped.namespaced()).isFalse();
    assertThat(clusterScoped.columns().stream().map(ColumnDef::key).toList())
        .containsExactly("kind", "name", "age");
  }

  @Test
  void resolution_aliases_and_deregister_roundtrip() {
    registry.registerDynamic(widgetCrd()).orElseThrow();

    KindDef byQualified = registry.resolve("widgets.example.com").orElseThrow();
    assertThat(registry.resolve("widgets")).containsSame(byQualified);
    assertThat(registry.resolve("Widget")).containsSame(byQualified);
    assertThat(registry.resolve("widget")).containsSame(byQualified);

    assertThat(registry.deregister("widgets.example.com")).isTrue();
    assertThat(registry.resolve("widgets.example.com")).isEmpty();
    assertThat(registry.resolve("widgets")).isEmpty();
    assertThat(registry.resolve("Widget")).isEmpty();

    // static kinds are permanent — deregister is a no-op for them
    assertThat(registry.deregister("pods")).isFalse();
    assertThat(registry.resolve("pods")).isPresent();
  }
}
