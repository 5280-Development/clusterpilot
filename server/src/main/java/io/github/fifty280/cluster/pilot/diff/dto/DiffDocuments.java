package io.github.fifty280.cluster.pilot.diff.dto;

/**
 * REQ-103.2 — the two documents of a resource diff, returned in one response.
 *
 * @param source the live source object: which connected context it came from
 *     plus its normalized YAML document
 * @param target the comparison document: a human-readable description of what
 *     was resolved (e.g. another live ref or the last-applied annotation) plus
 *     its normalized YAML document
 */
public record DiffDocuments(SourceDocument source, TargetDocument target) {

  /** The live object the diff was requested for. */
  public record SourceDocument(
      String context, String namespace, String kind, String name, String yaml) {}

  /**
   * The resolved comparison side. {@code description} identifies the target
   * in display terms — {@code context/namespace/kind/name} for a live target,
   * the annotation key for a last-applied target.
   */
  public record TargetDocument(String description, String yaml) {}
}
