package io.github.fifty280.cluster.pilot.helm.dto;

/**
 * REQ-106.3 — request bodies for the helm write endpoints. One record per
 * lifecycle verb so each endpoint declares exactly the fields it accepts.
 */
public final class HelmOpRequest {

  private HelmOpRequest() {}

  /**
   * {@code POST .../helm/install} — {@code values} is an optional YAML
   * document passed to helm via {@code --values <temp-file>}.
   */
  public record Install(String name, String namespace, String chart, String values) {}

  /**
   * {@code POST .../helm/upgrade} — {@code chart} is required (helm cannot
   * upgrade without one); {@code values} is optional, handled like install.
   */
  public record Upgrade(String name, String namespace, String chart, String values) {}

  /** {@code POST .../helm/rollback} — {@code revision} must be ≥ 1. */
  public record Rollback(String name, String namespace, Integer revision) {}

  /** {@code POST .../helm/uninstall}. */
  public record Uninstall(String name, String namespace) {}
}
