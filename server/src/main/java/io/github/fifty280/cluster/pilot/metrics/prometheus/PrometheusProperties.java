package io.github.fifty280.cluster.pilot.metrics.prometheus;

import java.util.Map;
import java.util.Optional;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * REQ-401.2 — Prometheus configuration. Per-context base-URL overrides live
 * under {@code clusterpilot.prometheus.urls.<context>} (the kubeconfig context
 * name); when set for a connection the override always wins over the bounded
 * in-cluster auto-detection of {@link PrometheusDiscovery} (ConOps §3.1/§4).
 *
 * <p>Example: {@code clusterpilot.prometheus.urls.prod=http://prometheus.monitoring:9090}.
 * Context names containing {@code .} or {@code [} characters need bracket
 * notation: {@code clusterpilot.prometheus.urls[gke.p.europe.c1]=http://…}.
 */
@ConfigurationProperties(prefix = "clusterpilot.prometheus")
public record PrometheusProperties(

    /** Per-context Prometheus base URLs, keyed by kubeconfig context name. */
    Map<String, String> urls) {

  public PrometheusProperties {
    urls = urls == null ? Map.of() : Map.copyOf(urls);
  }

  /** The configured override URL for {@code context}, if any (blank = absent). */
  public Optional<String> urlFor(String context) {
    return Optional.ofNullable(urls.get(context)).filter(u -> !u.isBlank());
  }
}
