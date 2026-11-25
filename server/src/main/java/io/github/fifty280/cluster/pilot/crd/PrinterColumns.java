package io.github.fifty280.cluster.pilot.crd;

import io.github.fifty280.cluster.pilot.resource.dto.TableModel.CellType;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.CellValue;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.ColumnDef;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceColumnDefinition;
import io.github.fifty280.cluster.pilot.json.KubeJson;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * REQ-104.2 — maps a CRD's {@code additionalPrinterColumns} onto
 * {@link ColumnDef}s plus extractors that read the same JSON paths out of a
 * {@link GenericKubernetesResource}'s unstructured fields
 * ({@code spec}/{@code status}/…), mirroring what {@code kubectl get} prints
 * for the CRD.
 *
 * <p>JSON paths are the Kubernetes printer-column dialect: a leading dot
 * followed by dot-separated fields with optional {@code [n]} list indexes
 * ({@code .spec.containers[0].image}). The {@code metadata} root resolves
 * against the resource's real {@code ObjectMeta}; every other root reads from
 * {@link GenericKubernetesResource#getAdditionalProperties()}.
 *
 * <p>Type mapping: {@code string}→TEXT, {@code integer}/{@code number}→NUMBER,
 * {@code date}→AGE, {@code boolean}→TEXT; absent/unknown types default to
 * TEXT. A path that resolves to nothing yields an empty cell of the column's
 * type rather than failing the row.
 */
public final class PrinterColumns {

  private PrinterColumns() {}

  /** One printer column: table definition + extractor over a custom resource. */
  public record PrinterColumn(
      ColumnDef def, Function<GenericKubernetesResource, CellValue> extractor) {}

  /**
   * Keys already claimed by the registry's framing columns — a printer column
   * landing on one gets a numeric suffix so it can never clobber the Kind /
   * Name / Namespace / Age cells.
   */
  private static final Set<String> RESERVED_KEYS = Set.of("kind", "name", "namespace", "age");

  /** One dot-path segment: a field name plus zero or more {@code [n]} indexes. */
  private static final Pattern SEGMENT = Pattern.compile("([^\\[\\]]*)((?:\\[\\d+\\])*)");

  private static final Pattern INDEX = Pattern.compile("\\[(\\d+)\\]");

  /**
   * Maps a version's {@code additionalPrinterColumns} to ordered
   * {@link PrinterColumn}s. Columns with no {@code jsonPath} are skipped
   * (Kubernetes requires the field; defensive).
   */
  public static List<PrinterColumn> columns(List<CustomResourceColumnDefinition> defs) {
    if (defs == null || defs.isEmpty()) {
      return List.of();
    }
    Set<String> used = new HashSet<>(RESERVED_KEYS);
    List<PrinterColumn> out = new ArrayList<>();
    for (CustomResourceColumnDefinition def : defs) {
      String jsonPath = def.getJsonPath();
      if (jsonPath == null || jsonPath.isBlank()) {
        continue;
      }
      String key = uniqueKey(columnKey(jsonPath, def.getName()), used);
      CellType type = cellType(def.getType());
      String label = def.getName() != null && !def.getName().isBlank() ? def.getName() : key;
      out.add(
          new PrinterColumn(
              new ColumnDef(key, label, type, false),
              resource -> toCell(type, eval(resource, jsonPath))));
    }
    return List.copyOf(out);
  }

  // ---- JSON path ------------------------------------------------------------

  /**
   * Evaluates a printer-column JSON path against a custom resource. Returns
   * {@code null} when any step misses.
   */
  static Object eval(GenericKubernetesResource resource, String jsonPath) {
    String path = jsonPath.startsWith(".") ? jsonPath.substring(1) : jsonPath;
    if (path.isBlank()) {
      return null;
    }
    Object node = null;
    boolean first = true;
    for (String rawSegment : path.split("(?<!\\\\)\\.")) {
      Matcher m = SEGMENT.matcher(rawSegment);
      if (!m.matches()) {
        return null;
      }
      String field = m.group(1).replace("\\.", ".");
      if (!field.isEmpty()) {
        node = first ? rootValue(resource, field) : field(node, field);
        first = false;
        if (node == null) {
          return null;
        }
      }
      Matcher indexes = INDEX.matcher(m.group(2));
      while (indexes.find()) {
        int i;
        try {
          i = Integer.parseInt(indexes.group(1));
        } catch (NumberFormatException e) {
          // An index that doesn't fit an int can never address a list
          // element — a malformed CRD column must not throw the row over.
          return null;
        }
        if (!(node instanceof List<?> list) || i < 0 || i >= list.size()) {
          return null;
        }
        node = list.get(i);
        if (node == null) {
          return null;
        }
      }
    }
    return node;
  }

  /** Field lookup one level down — only maps can be descended into. */
  private static Object field(Object node, String field) {
    return node instanceof Map<?, ?> map ? map.get(field) : null;
  }

  /** The root segment resolves against the resource's declared/unstructured fields. */
  private static Object rootValue(GenericKubernetesResource root, String field) {
    return switch (field) {
      case "metadata" -> toMap(root.getMetadata());
      case "apiVersion" -> root.getApiVersion();
      case "kind" -> root.getKind();
      default ->
          root.getAdditionalProperties() != null
              ? root.getAdditionalProperties().get(field)
              : null;
    };
  }

  /** {@code ObjectMeta} isn't in additionalProperties — expose it as a map. */
  private static Object toMap(Object pojo) {
    if (pojo == null) {
      return null;
    }
    return KubeJson.MAPPER.convertValue(pojo, Map.class);
  }

  // ---- cell typing ----------------------------------------------------------

  static CellType cellType(String crdType) {
    if (crdType == null) {
      return CellType.TEXT;
    }
    return switch (crdType.toLowerCase()) {
      case "integer", "number" -> CellType.NUMBER;
      case "date" -> CellType.AGE;
      default -> CellType.TEXT; // string, boolean, unknown
    };
  }

  static CellValue toCell(CellType type, Object value) {
    if (value == null) {
      return CellValue.empty(type);
    }
    return switch (type) {
      case NUMBER -> numberCell(value);
      case AGE -> ageCell(value);
      default -> CellValue.text(value.toString());
    };
  }

  private static CellValue numberCell(Object value) {
    if (value instanceof Number n) {
      double d = n.doubleValue();
      if (d == Math.rint(d) && Math.abs(d) < 9e15) {
        return CellValue.number(n.longValue());
      }
      return CellValue.number(d, n.toString());
    }
    try {
      double d = Double.parseDouble(value.toString());
      return d == Math.rint(d)
          ? CellValue.number((long) d)
          : CellValue.number(d, value.toString());
    } catch (NumberFormatException e) {
      return CellValue.empty(CellType.NUMBER);
    }
  }

  private static CellValue ageCell(Object value) {
    try {
      return CellValue.age(value.toString());
    } catch (RuntimeException e) {
      return CellValue.empty(CellType.AGE);
    }
  }

  // ---- column keys -----------------------------------------------------------

  /**
   * Column key = the JSON path's last field segment ({@code .spec.replicas} →
   * {@code replicas}); falls back to a whitespace-stripped lowercase column
   * name when the path has none.
   */
  static String columnKey(String jsonPath, String columnName) {
    String path = jsonPath.startsWith(".") ? jsonPath.substring(1) : jsonPath;
    String last = null;
    for (String rawSegment : path.split("(?<!\\\\)\\.")) {
      Matcher m = SEGMENT.matcher(rawSegment);
      if (m.matches() && !m.group(1).isBlank()) {
        last = m.group(1).replace("\\.", ".");
      }
    }
    if (last != null) {
      return last;
    }
    return columnName != null && !columnName.isBlank()
        ? columnName.replaceAll("\\s+", "").toLowerCase()
        : "column";
  }

  private static String uniqueKey(String base, Set<String> used) {
    String key = base;
    int i = 2;
    while (!used.add(key)) {
      key = base + "-" + i++;
    }
    return key;
  }
}
