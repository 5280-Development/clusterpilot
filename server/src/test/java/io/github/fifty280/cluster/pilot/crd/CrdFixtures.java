package io.github.fifty280.cluster.pilot.crd;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceColumnDefinitionBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionNamesBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionSpecBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionVersion;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionVersionBuilder;
import java.util.LinkedHashMap;
import java.util.Map;

/** Fixture CRDs and CRs for the discovery/printer-column tests. */
public final class CrdFixtures {

  private CrdFixtures() {}

  /**
   * A namespaced {@code widgets.example.com} CRD (v1, storage+served) without
   * printer columns.
   */
  public static CustomResourceDefinition widgetCrd() {
    return crd("widgets", "widget", "Widget", "example.com", "Namespaced", version("v1"));
  }

  /** The widget CRD with a representative set of additionalPrinterColumns. */
  public static CustomResourceDefinition widgetCrdWithColumns() {
    return crd(
        "widgets",
        "widget",
        "Widget",
        "example.com",
        "Namespaced",
        new CustomResourceDefinitionVersionBuilder()
            .withName("v1")
            .withServed(true)
            .withStorage(true)
            .withAdditionalPrinterColumns(
                new CustomResourceColumnDefinitionBuilder()
                    .withName("Replicas")
                    .withType("integer")
                    .withJsonPath(".spec.replicas")
                    .build(),
                new CustomResourceColumnDefinitionBuilder()
                    .withName("Phase")
                    .withType("string")
                    .withJsonPath(".status.phase")
                    .build(),
                new CustomResourceColumnDefinitionBuilder()
                    .withName("Ready")
                    .withType("boolean")
                    .withJsonPath(".status.ready")
                    .build(),
                new CustomResourceColumnDefinitionBuilder()
                    .withName("Since")
                    .withType("date")
                    .withJsonPath(".status.since")
                    .build())
            .build());
  }

  /** A cluster-scoped CRD (no namespace column expected in the KindDef). */
  public static CustomResourceDefinition clusterScopedCrd() {
    return crd("gadgets", "gadget", "Gadget", "example.com", "Cluster", version("v1"));
  }

  public static CustomResourceDefinition crd(
      String plural,
      String singular,
      String kind,
      String group,
      String scope,
      CustomResourceDefinitionVersion... versions) {
    return new CustomResourceDefinitionBuilder()
        .withMetadata(new ObjectMetaBuilder().withName(plural + "." + group).build())
        .withSpec(
            new CustomResourceDefinitionSpecBuilder()
                .withGroup(group)
                .withScope(scope)
                .withNames(
                    new CustomResourceDefinitionNamesBuilder()
                        .withPlural(plural)
                        .withSingular(singular)
                        .withKind(kind)
                        .build())
                .withVersions(versions)
                .build())
        .build();
  }

  public static CustomResourceDefinitionVersion version(String name) {
    return new CustomResourceDefinitionVersionBuilder()
        .withName(name)
        .withServed(true)
        .withStorage(true)
        .build();
  }

  /** A {@code widgets.example.com} custom resource with spec/status fields. */
  public static GenericKubernetesResource widgetCr(String name, String namespace) {
    GenericKubernetesResource cr = new GenericKubernetesResource();
    cr.setApiVersion("example.com/v1");
    cr.setKind("Widget");
    cr.setMetadata(
        new ObjectMetaBuilder()
            .withName(name)
            .withNamespace(namespace)
            .withUid("uid-" + name)
            .withCreationTimestamp("2026-11-14T10:00:00Z")
            .build());
    Map<String, Object> props = new LinkedHashMap<>();
    props.put("spec", Map.of("replicas", 3));
    props.put(
        "status",
        Map.of("phase", "Active", "ready", true, "since", "2026-11-14T10:05:00Z"));
    cr.setAdditionalProperties(props);
    return cr;
  }
}
