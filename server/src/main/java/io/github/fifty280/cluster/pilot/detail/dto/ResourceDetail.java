package io.github.fifty280.cluster.pilot.detail.dto;

import io.github.fifty280.cluster.pilot.resource.dto.TableModel.CellValue;
import java.util.List;
import java.util.Map;

/**
 * REQ-007.1 — the resource detail DTO behind the tabbed detail view: the
 * overview summary fields (the registry's labeled, typed cells), the object's
 * YAML, resource-scoped events (involved-object match), and the declared
 * kind-specific tab list the UI resolves through its detail-tabs registry.
 *
 * @param context kubeconfig context the object lives in
 * @param kind lowercase plural resource name (e.g. {@code "pods"})
 * @param kindName the API kind (e.g. {@code "Pod"})
 * @param namespace object namespace; {@code null} for cluster-scoped kinds
 * @param name object name
 * @param uid object uid (identity for tombstone/involved matching)
 * @param overview labeled summary fields in registry column order
 * @param yaml the object's YAML document
 * @param events events whose involvedObject addresses this object,
 *     most recent first
 * @param tabs declared kind-specific tab ids (e.g. {@code "logs"},
 *     {@code "pods"}) — the UI's Overview/YAML/Events base tabs are implicit
 * @param metadata generic object metadata (labels, annotations,
 *     ownerReferences, creationTimestamp) — identical for every kind
 *     incl. CRDs
 * @param conditions the object's {@code status.conditions} entries read
 *     generically (absent → empty list)
 * @param sections per-kind structured section payloads for the Overview tab
 *     (pod containers, service ports, node capacity/addresses/taints,
 *     workload selector strings) — empty for every other kind incl. CRDs
 */
public record ResourceDetail(
    String context,
    String kind,
    String kindName,
    String namespace,
    String name,
    String uid,
    List<Field> overview,
    String yaml,
    List<EventEntry> events,
    List<String> tabs,
    Metadata metadata,
    List<Condition> conditions,
    Map<String, Object> sections) {

  /** One overview field: registry column key/label + the typed cell value. */
  public record Field(String key, String label, CellValue value) {}

  /**
   * One involved-object event. {@code object} is the involved reference as
   * {@code "Kind/name"}; {@code firstSeen}/{@code lastSeen} are ISO-8601
   * timestamps (null when the event carries neither a timestamp nor an
   * eventTime/series).
   */
  public record EventEntry(
      String uid,
      String name,
      String type,
      String reason,
      String message,
      String object,
      Integer count,
      String firstSeen,
      String lastSeen) {}

  /** Generic object metadata — identical for every kind incl. CRDs. */
  public record Metadata(
      Map<String, String> labels,
      Map<String, String> annotations,
      List<OwnerRef> ownerReferences,
      String creationTimestamp) {}

  /** One owner reference — the UI renders a link to the parent's detail. */
  public record OwnerRef(String kind, String name, String uid, Boolean controller) {}

  /** One {@code status.conditions} entry (absent → empty list). */
  public record Condition(
      String type, String status, String reason, String message, String lastTransitionTime) {}
}
