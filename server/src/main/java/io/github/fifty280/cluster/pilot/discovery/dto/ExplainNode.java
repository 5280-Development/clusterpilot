package io.github.fifty280.cluster.pilot.discovery.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * REQ-912 — one node of a kind's OpenAPI documentation tree, in the shape
 * {@code kubectl explain} prints: a field name, its display type
 * ({@code string}, {@code []Object}, {@code map[string]string}, …), the
 * schema description, and — for object/array-of-object fields — the nested
 * {@code fields}. Leaf fields carry an empty {@code fields} list.
 */
@Schema(name = "ExplainNode", description = "One node of a kind's schema documentation tree")
public record ExplainNode(
    @Schema(description = "Field name — the kind name on the root node") String name,
    @Schema(
            description =
                "kubectl-style display type: string | integer | boolean | number |"
                    + " IntOrString | Object | []<type> | map[string]<type>",
            example = "[]Object")
        String type,
    @Schema(description = "The schema's description text") String description,
    @Schema(description = "Nested fields for object / array-of-object nodes")
        List<ExplainNode> fields) {}
