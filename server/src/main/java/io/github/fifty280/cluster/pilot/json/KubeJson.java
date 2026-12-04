package io.github.fifty280.cluster.pilot.json;

import io.fabric8.kubernetes.model.jackson.GoCompatibilityModule;
import io.fabric8.kubernetes.model.jackson.UnmatchedFieldTypeModule;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared Jackson mapper for Kubernetes-shaped JSON. Mirrors the mapper
 * fabric8 builds internally in {@code KubernetesSerialization} — the client's
 * singleton must not be mutated by callers. Jackson 3 ({@code tools.jackson})
 * because fabric8 8.x model classes carry jackson-3-only serializers
 * ({@code Quantity}, {@code IntOrString}, …) that a Jackson 2 mapper silently
 * renders as bean internals. Java-time support is built into jackson-databind
 * 3 — no jsr310 module.
 */
public final class KubeJson {

  private KubeJson() {}

  public static final JsonMapper MAPPER =
      JsonMapper.builder()
          .addModules(
              new GoCompatibilityModule(), new UnmatchedFieldTypeModule())
          .disable(DeserializationFeature.FAIL_ON_INVALID_SUBTYPE)
          .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
          .disable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
          .build();
}
