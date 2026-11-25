package io.github.fifty280.cluster.pilot.resource.dto;

import com.fasterxml.jackson.annotation.JsonValue;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * REQ-004.1 — the kind-agnostic table model consumed by the generic UI table
 * (ConOps §5 ResourceService normalized DTO): ordered column definitions plus
 * rows of typed cell values. The same {@link Row} shape is embedded in
 * {@code resource-delta} frames, so watch deltas patch table rows in place
 * without kind-specific client code.
 *
 * @param context kubeconfig context the rows came from
 * @param kind lowercase plural resource name (e.g. {@code "pods"})
 * @param columns ordered column definitions
 * @param rows normalized rows — identity is (context, namespace, name, uid)
 */
public record TableModel(
    String context, String kind, List<ColumnDef> columns, List<Row> rows) {

  /**
   * One column. {@code mandatory} columns (Kind, Name) may not be hidden by
   * column customization (REQ-004.6); {@code type} drives the UI's type-aware
   * sort (REQ-004.3).
   */
  public record ColumnDef(String key, String label, CellType type, boolean mandatory) {}

  /** Cell value types understood by the table's type-aware sort/rendering. */
  public enum CellType {
    TEXT,
    NUMBER,
    AGE,
    STATUS;

    /** Wire spelling: lowercase, e.g. {@code "status"}. */
    @JsonValue
    public String json() {
      return name().toLowerCase();
    }
  }

  /**
   * One typed cell. {@code value} is the sortable form (String for
   * text/status, Number for number, epoch millis for age); {@code display}
   * is the render string, which may differ from {@code value} for compound
   * cells like {@code READY "1/2"} (sorted by the ready fraction).
   */
  public record CellValue(CellType type, Object value, String display) {

    public static CellValue empty(CellType type) {
      return new CellValue(type, null, "");
    }

    public static CellValue text(String s) {
      return s == null ? empty(CellType.TEXT) : new CellValue(CellType.TEXT, s, s);
    }

    public static CellValue status(String s) {
      return s == null ? empty(CellType.STATUS) : new CellValue(CellType.STATUS, s, s);
    }

    public static CellValue number(long n) {
      return new CellValue(CellType.NUMBER, n, Long.toString(n));
    }

    /** Numeric cell with a compound display string (e.g. ready "1/2"). */
    public static CellValue number(double sortValue, String display) {
      return new CellValue(CellType.NUMBER, sortValue, display);
    }

    /**
     * Age cell on an ISO-8601 timestamp: the sort value is epoch millis so
     * ordering is numeric; the timestamp itself is the display form (the UI
     * renders it as a relative age).
     */
    public static CellValue age(String timestamp) {
      if (timestamp == null || timestamp.isBlank()) {
        return empty(CellType.AGE);
      }
      return new CellValue(
          CellType.AGE, Instant.parse(timestamp).toEpochMilli(), timestamp);
    }
  }

  /**
   * One normalized row. Identity — (context, namespace, name, uid) — matches
   * the {@code resource-delta} frame fields so delta updates map onto rows.
   * {@code cells} is keyed by {@link ColumnDef#key()}.
   *
   * @param labels the object's labels — selector-mode matching for embedded
   *     views (phase 6)
   * @param ownerUids ownerReference uids — lets {@code resource-delta} frames
   *     be client-matched to an embedded view (phase 6)
   */
  public record Row(
      String context,
      String namespace,
      String name,
      String uid,
      Map<String, CellValue> cells,
      Map<String, String> labels,
      List<String> ownerUids) {}
}
