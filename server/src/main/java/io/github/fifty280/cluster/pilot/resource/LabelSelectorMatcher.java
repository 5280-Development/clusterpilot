package io.github.fifty280.cluster.pilot.resource;

import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.LabelSelectorRequirement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Minimal Kubernetes label-selector matcher for in-memory filtering of
 * informer-cache objects (the table endpoint's {@code ?selector=} param and
 * client-mirrored delta filtering). Supports the full selector grammar
 * kubectl accepts on {@code --selector}: {@code k}, {@code !k},
 * {@code k=v} / {@code k==v} / {@code k!=v}, {@code k in (a,b)},
 * {@code k notin (a,b)}, comma-ANDed.
 */
public final class LabelSelectorMatcher {

  /** Thrown on malformed selector input — mapped to HTTP 400 at the controller. */
  public static final class SelectorParseException extends IllegalArgumentException {
    public SelectorParseException(String message) {
      super(message);
    }
  }

  private interface Req {
    boolean test(Map<String, String> labels);
  }

  private final List<Req> reqs;

  private LabelSelectorMatcher(List<Req> reqs) {
    this.reqs = reqs;
  }

  public boolean matches(Map<String, String> labels) {
    Map<String, String> l = labels == null ? Map.of() : labels;
    for (Req r : reqs) {
      if (!r.test(l)) {
        return false;
      }
    }
    return true;
  }

  /** Parse a selector string; {@code null}/blank matches everything. */
  public static LabelSelectorMatcher parse(String selector) {
    List<Req> reqs = new ArrayList<>();
    if (selector != null && !selector.isBlank()) {
      for (String part : splitRequirements(selector)) {
        reqs.add(parseReq(part.trim()));
      }
    }
    return new LabelSelectorMatcher(reqs);
  }

  /**
   * Split on requirement-separating commas only — commas inside an
   * {@code in (…)}/{@code notin (…)} value list belong to the requirement.
   */
  private static List<String> splitRequirements(String selector) {
    List<String> parts = new ArrayList<>();
    int depth = 0;
    StringBuilder current = new StringBuilder();
    for (int i = 0; i < selector.length(); i++) {
      char c = selector.charAt(i);
      if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      }
      if (c == ',' && depth == 0) {
        parts.add(current.toString());
        current.setLength(0);
      } else {
        current.append(c);
      }
    }
    parts.add(current.toString());
    return parts;
  }

  private static Req parseReq(String s) {
    if (s.isEmpty()) {
      throw new SelectorParseException("empty selector requirement");
    }
    if (s.startsWith("!")) {
      String key = key(s.substring(1).trim());
      return l -> !l.containsKey(key);
    }
    String sl = s.toLowerCase();
    int in = sl.indexOf(" in ");
    int notin = sl.indexOf(" notin ");
    if (notin > 0) {
      String key = key(s.substring(0, notin).trim());
      List<String> vals = values(s.substring(notin + " notin ".length()));
      return l -> !vals.contains(l.get(key));
    }
    if (in > 0) {
      String key = key(s.substring(0, in).trim());
      List<String> vals = values(s.substring(in + " in ".length()));
      return l -> vals.contains(l.get(key));
    }
    int ne = s.indexOf("!=");
    int eq = s.indexOf('=');
    if (ne > 0) {
      String key = key(s.substring(0, ne).trim());
      String val = value(s.substring(ne + 2).trim());
      return l -> !val.equals(l.get(key));
    }
    if (eq > 0) {
      String key = key(s.substring(0, eq).trim());
      int valStart = eq + (eq + 1 < s.length() && s.charAt(eq + 1) == '=' ? 2 : 1);
      String val = value(s.substring(valStart).trim());
      return l -> val.equals(l.get(key));
    }
    if (s.contains("=") || s.contains(" ")) {
      throw new SelectorParseException("malformed requirement: " + s);
    }
    String key = key(s);
    return l -> l.containsKey(key);
  }

  private static List<String> values(String s) {
    String t = s.trim();
    if (!t.startsWith("(") || !t.endsWith(")")) {
      throw new SelectorParseException("in/notin requires parenthesized values: " + s);
    }
    List<String> out = new ArrayList<>();
    for (String v : t.substring(1, t.length() - 1).split(",")) {
      out.add(value(v.trim()));
    }
    return out;
  }

  private static String key(String k) {
    if (!k.matches("[A-Za-z0-9]([A-Za-z0-9_.\\-/]*[A-Za-z0-9])?") || k.length() > 317) {
      throw new SelectorParseException("bad label key: " + k);
    }
    return k;
  }

  private static String value(String v) {
    if (v.isEmpty() || v.length() > 63 || !v.matches("[A-Za-z0-9]([A-Za-z0-9_.\\-]*[A-Za-z0-9])?")) {
      throw new SelectorParseException("bad label value: " + v);
    }
    return v;
  }

  /**
   * Serialize a typed {@link LabelSelector} back to selector syntax — used by
   * the detail sections to hand a workload's {@code spec.selector} to the UI
   * for its embedded related-pods fetch.
   */
  public static String print(LabelSelector sel) {
    if (sel == null) {
      return "";
    }
    List<String> parts = new ArrayList<>();
    if (sel.getMatchLabels() != null) {
      sel.getMatchLabels().forEach((k, v) -> parts.add(k + "=" + v));
    }
    if (sel.getMatchExpressions() != null) {
      for (LabelSelectorRequirement e : sel.getMatchExpressions()) {
        String vals = e.getValues() == null ? "" : String.join(",", e.getValues());
        String operator = e.getOperator();
        if (operator == null) {
          continue; // a requirement without an operator has no selector syntax — skip
        }
        switch (operator) {
          case "In" -> parts.add(e.getKey() + " in (" + vals + ")");
          case "NotIn" -> parts.add(e.getKey() + " notin (" + vals + ")");
          case "Exists" -> parts.add(e.getKey());
          case "DoesNotExist" -> parts.add("!" + e.getKey());
          default -> { /* unknown operator — skip, never throw */ }
        }
      }
    }
    return String.join(",", parts);
  }
}
