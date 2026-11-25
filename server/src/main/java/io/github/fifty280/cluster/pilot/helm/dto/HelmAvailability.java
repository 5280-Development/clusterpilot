package io.github.fifty280.cluster.pilot.helm.dto;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * REQ-106.1 — outcome of resolving a usable {@code helm} binary. When
 * {@code available} is true, {@code path} is the executable and {@code source}
 * says where it came from; when false both are null. {@code version} is the
 * binary's reported version ({@code v3.x.y}), best-effort — null when it could
 * not be determined.
 */
public record HelmAvailability(boolean available, String path, Source source, String version) {

  /** Where the resolved binary came from. */
  public enum Source {
    /** Version-pinned, checksum-verified binary under {@code ~/.clusterpilot/bin/}. */
    MANAGED,
    /** A {@code helm} discovered on the process {@code PATH}. */
    PATH;

    @JsonValue
    public String json() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** No managed binary could be obtained and no {@code helm} exists on PATH. */
  public static HelmAvailability unavailable() {
    return new HelmAvailability(false, null, null, null);
  }
}
