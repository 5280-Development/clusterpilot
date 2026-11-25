package io.github.fifty280.cluster.pilot.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.fifty280.cluster.pilot.discovery.ExplainService.UnknownPathException;
import io.github.fifty280.cluster.pilot.discovery.dto.ExplainNode;
import io.github.fifty280.cluster.pilot.json.KubeJson;
import java.io.IOException;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * REQ-912 — the {@link ExplainService} projection unit tests: a canned
 * OpenAPI v2 {@code definitions} document exercises {@code $ref} resolution,
 * kubectl display types, the recursion guard and {@code ?path} drilling —
 * independent of the HTTP fetch the endpoint performs.
 */
class ExplainServiceTest {

  private static JsonNode defs() throws IOException {
    return KubeJson.MAPPER
        .readTree(
            """
            {
              "definitions": {
                "io.k8s.api.core.v1.Pod": {
                  "description": "Pod is a collection of containers.",
                  "properties": {
                    "apiVersion": {"type": "string"},
                    "kind": {"type": "string"},
                    "metadata": {
                      "$ref": "#/definitions/io.k8s.meta.v1.ObjectMeta"
                    },
                    "spec": {
                      "description": "Specification of the desired behavior.",
                      "$ref": "#/definitions/io.k8s.api.core.v1.PodSpec"
                    },
                    "status": {
                      "$ref": "#/definitions/io.k8s.api.core.v1.PodStatus"
                    }
                  }
                },
                "io.k8s.meta.v1.ObjectMeta": {
                  "description": "Standard object's metadata.",
                  "properties": {
                    "name": {"type": "string", "description": "Unique name."},
                    "labels": {
                      "type": "object",
                      "description": "Map of labels.",
                      "additionalProperties": {"type": "string"}
                    }
                  }
                },
                "io.k8s.api.core.v1.PodSpec": {
                  "description": "Description of a pod.",
                  "properties": {
                    "containers": {
                      "type": "array",
                      "description": "List of containers.",
                      "items": {"$ref": "#/definitions/io.k8s.api.core.v1.Container"}
                    },
                    "nodeName": {"type": "string"},
                    "hostPort": {
                      "type": "string",
                      "x-kubernetes-int-or-string": true
                    }
                  }
                },
                "io.k8s.api.core.v1.Container": {
                  "properties": {
                    "name": {"type": "string", "description": "Container name."},
                    "image": {"type": "string", "description": "Image name."},
                    "args": {
                      "type": "array",
                      "items": {"type": "string"}
                    }
                  }
                },
                "io.k8s.api.core.v1.PodStatus": {
                  "properties": {
                    "phase": {"type": "string"}
                  }
                },
                "io.k8s.recursive.v1.Self": {
                  "description": "A self-referencing schema.",
                  "properties": {
                    "child": {
                      "description": "A nested self.",
                      "$ref": "#/definitions/io.k8s.recursive.v1.Self"
                    }
                  }
                }
              }
            }
            """)
        .path("definitions");
  }

  private static ExplainNode tree(String key) throws IOException {
    JsonNode definitions = defs();
    String name = key.substring(key.lastIndexOf('.') + 1);
    return ExplainService.toTree(name, definitions.path(key), definitions, Set.of());
  }

  private static ExplainNode field(ExplainNode node, String name) {
    return node.fields().stream()
        .filter(f -> f.name().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no field " + name + " in " + node));
  }

  @Test
  void rootProjectsKindDescriptionAndFields() throws IOException {
    ExplainNode pod = tree("io.k8s.api.core.v1.Pod");

    assertThat(pod.name()).isEqualTo("Pod");
    assertThat(pod.type()).isEqualTo("Object");
    assertThat(pod.description()).isEqualTo("Pod is a collection of containers.");
    assertThat(pod.fields().stream().map(ExplainNode::name).toList())
        .containsExactly("apiVersion", "kind", "metadata", "spec", "status");
  }

  @Test
  void refFieldsResolveToTheTargetDefinitionsProperties() throws IOException {
    ExplainNode pod = tree("io.k8s.api.core.v1.Pod");

    ExplainNode metadata = field(pod, "metadata");
    assertThat(metadata.type()).isEqualTo("Object");
    // the field had no description — the definition's is used
    assertThat(metadata.description()).isEqualTo("Standard object's metadata.");
    assertThat(field(metadata, "name").description()).isEqualTo("Unique name.");

    ExplainNode spec = field(pod, "spec");
    // the field's own description wins over the referenced definition's
    assertThat(spec.description()).isEqualTo("Specification of the desired behavior.");
    assertThat(field(spec, "nodeName").type()).isEqualTo("string");
  }

  @Test
  void kubectlDisplayTypes() throws IOException {
    ExplainNode pod = tree("io.k8s.api.core.v1.Pod");
    ExplainNode spec = field(pod, "spec");

    assertThat(field(spec, "containers").type()).isEqualTo("[]Object");
    assertThat(field(spec, "hostPort").type()).isEqualTo("IntOrString");
    ExplainNode container = field(field(spec, "containers"), "args");
    assertThat(container.type()).isEqualTo("[]string");
    assertThat(field(field(pod, "metadata"), "labels").type())
        .isEqualTo("map[string]string");
  }

  @Test
  void arrayOfRefFieldsExposeTheElementsProperties() throws IOException {
    ExplainNode containers =
        ExplainService.drill(tree("io.k8s.api.core.v1.Pod"), "spec.containers");

    assertThat(containers.name()).isEqualTo("containers");
    assertThat(containers.type()).isEqualTo("[]Object");
    assertThat(containers.description()).isEqualTo("List of containers.");
    assertThat(containers.fields().stream().map(ExplainNode::name).toList())
        .containsExactly("name", "image", "args");
  }

  @Test
  void recursiveRefsTerminateFieldless() throws IOException {
    ExplainNode self = tree("io.k8s.recursive.v1.Self");

    ExplainNode child = field(self, "child");
    assertThat(child.type()).isEqualTo("Object");
    assertThat(child.description()).isEqualTo("A nested self.");
    // The first child level expands Self's properties; the grandchild
    // re-enters the Self definition already on the ancestor chain — the
    // recursion guard leaves it without nested fields.
    ExplainNode grandchild = field(child, "child");
    assertThat(grandchild.type()).isEqualTo("Object");
    assertThat(grandchild.fields()).isEmpty();
  }

  @Test
  void drillReturnsSubtreeAndRejectsUnknownSegments() throws IOException {
    ExplainNode pod = tree("io.k8s.api.core.v1.Pod");

    assertThat(ExplainService.drill(pod, "metadata.name").name()).isEqualTo("name");
    assertThat(ExplainService.drill(pod, null).name()).isEqualTo("Pod");
    assertThat(ExplainService.drill(pod, "  ").name()).isEqualTo("Pod");

    assertThatThrownBy(() -> ExplainService.drill(pod, "spec.bogus"))
        .isInstanceOf(UnknownPathException.class);
    // drilling under a leaf (map-typed labels has no fields)
    assertThatThrownBy(() -> ExplainService.drill(pod, "metadata.labels.app"))
        .isInstanceOf(UnknownPathException.class);
    // an empty segment is not a field
    assertThatThrownBy(() -> ExplainService.drill(pod, "spec..containers"))
        .isInstanceOf(UnknownPathException.class);
  }
}
