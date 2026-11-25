package io.github.fifty280.cluster.pilot.helm.dto;

import java.util.List;

/**
 * REQ-105.2 — release detail: the latest revision's record, its effective
 * values (chart defaults merged with the user-supplied overrides, as YAML),
 * the rendered manifest, and the revision history sorted ascending by
 * revision number.
 */
public record HelmReleaseDetail(
    HelmRelease release, String values, String manifest, List<HelmRevision> history) {

  /** One stored release revision — the per-entry row of the history tab. */
  public record HelmRevision(int revision, String status, String updated) {}
}
