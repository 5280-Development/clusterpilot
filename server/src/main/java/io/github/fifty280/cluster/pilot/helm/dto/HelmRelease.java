package io.github.fifty280.cluster.pilot.helm.dto;

/**
 * REQ-105.2 — one row of the releases table: the latest revision of a helm
 * release. {@code updated} is the last-deployed timestamp (ISO-8601, nullable).
 */
public record HelmRelease(
    String name,
    String namespace,
    String chart,
    String chartVersion,
    int revision,
    String status,
    String updated) {}
