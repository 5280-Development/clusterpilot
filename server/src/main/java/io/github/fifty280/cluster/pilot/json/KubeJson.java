package io.github.fifty280.cluster.pilot.json;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.fabric8.kubernetes.model.jackson.GoCompatibilityModule;
import io.fabric8.kubernetes.model.jackson.UnmatchedFieldTypeModule;

/**
 * Shared Jackson mapper for Kubernetes-shaped JSON. Mirrors the mapper
 * fabric8 builds internally in {@code KubernetesSerialization} — the static
 * {@code Serialization.jsonMapper()} accessor is deprecated because the
 * client's singleton must not be mutated by callers.
 */
public final class KubeJson {

  private KubeJson() {}

  public static final ObjectMapper MAPPER =
      new ObjectMapper()
          .registerModules(
              new JavaTimeModule(), new GoCompatibilityModule(), new UnmatchedFieldTypeModule())
          .disable(DeserializationFeature.FAIL_ON_INVALID_SUBTYPE)
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
          .disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);
}
