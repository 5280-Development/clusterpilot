package io.github.fifty280.cluster.pilot.node.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * REQ-901 — body of {@code PATCH …/taints}: taints to add and remove,
 * merge-patched onto {@code spec.taints}. {@code effect} must be one of
 * {@code NoSchedule | PreferNoSchedule | NoExecute}; a {@code remove}
 * entry with {@code null} effect drops every taint with that key
 * (kubectl {@code key-} semantics).
 */
@Schema(name = "TaintsRequest", description = "Taint add/remove lists merge-patched onto spec.taints")
public record TaintsRequest(List<TaintSpec> add, List<TaintRef> remove) {

  /** A taint to apply: required {@code key} and {@code effect}, optional {@code value}. */
  public record TaintSpec(String key, String value, String effect) {}

  /** A taint to drop: {@code key} plus optional {@code effect} (null = all effects for the key). */
  public record TaintRef(String key, String effect) {}
}
