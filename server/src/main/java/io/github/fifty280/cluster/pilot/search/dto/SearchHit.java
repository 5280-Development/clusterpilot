package io.github.fifty280.cluster.pilot.search.dto;

/**
 * REQ-201.1 — one search hit for the command palette.
 *
 * @param context the kubeconfig context the resource lives on
 * @param kind the {@code KindRegistry} key verbatim ({@code <plural>} for
 *     static kinds, {@code <plural>.<group>} for CRDs) — the palette routes
 *     to the detail view on it directly
 * @param kindName the API kind name for display (e.g. {@code "Pod"})
 * @param namespace the resource's namespace, {@code null} for cluster-scoped
 * @param name the resource name that matched the query
 */
public record SearchHit(
    String context, String kind, String kindName, String namespace, String name) {}
