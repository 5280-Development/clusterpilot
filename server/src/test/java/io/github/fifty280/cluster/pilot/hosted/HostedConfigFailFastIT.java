package io.github.fifty280.cluster.pilot.hosted;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.fifty280.cluster.pilot.ClusterPilotApplication;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.bind.BindException;

/**
 * REQ-001.3 — hosted mode must fail fast on boot when its explicit
 * configuration is absent or unusable. A hosted process without a working
 * OIDC configuration is a silently-open server, so startup must crash.
 */
class HostedConfigFailFastIT {

  /** A valid 32-byte vault key — the tests that exercise *other* failure
   * modes still need every required property bound so bean wiring proceeds. */
  private static final String VAULT_KEY_B64 =
      java.util.Base64.getEncoder()
          .encodeToString("0123456789abcdef0123456789abcdef".getBytes());

  private SpringApplicationBuilder hostedApp(Map<String, Object> overrides) {
    Map<String, Object> properties = new HashMap<>();
    properties.put("server.port", "0");
    properties.put("logging.level.root", "WARN");
    properties.putAll(overrides);
    return new SpringApplicationBuilder(ClusterPilotApplication.class)
        .web(WebApplicationType.SERVLET)
        .profiles("hosted")
        .properties(properties);
  }

  private static List<Throwable> causes(Throwable throwable) {
    List<Throwable> chain = new ArrayList<>();
    for (Throwable t = throwable; t != null; t = t.getCause()) {
      chain.add(t);
    }
    return chain;
  }

  @Test
  void missing_hosted_config_fails_boot() {
    assertThatThrownBy(
            () ->
                hostedApp(Map.of())
                    .run("--spring.datasource.url=jdbc:h2:mem:failfast-missing"))
        .as("hosted profile with no clusterpilot.hosted.* config must refuse to start")
        .satisfies(
            t ->
                assertThat(causes(t))
                    .as("startup failure must name the missing clusterpilot.hosted.* config")
                    .anyMatch(
                        e ->
                            (e instanceof BindException
                                    || e instanceof IllegalStateException)
                                && String.valueOf(e.getMessage())
                                    .contains("clusterpilot.hosted")));
  }

  @Test
  void unreachable_issuer_fails_boot() throws Exception {
    // Reserve-then-close a port so nothing listens there: OIDC discovery must
    // fail fast instead of starting an unprotected server. Values go on the
    // command line — application-hosted.yml's empty env placeholders would
    // otherwise outrank builder default-properties.
    int deadPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      deadPort = socket.getLocalPort();
    }
    assertThatThrownBy(
            () ->
                hostedApp(Map.of())
                    .run(
                        "--clusterpilot.hosted.issuer-uri=http://127.0.0.1:" + deadPort,
                        "--clusterpilot.hosted.client-id=clusterpilot",
                        "--clusterpilot.hosted.client-secret=secret",
                        "--clusterpilot.hosted.allowed-origins=http://localhost:4200",
                        "--clusterpilot.hosted.vault.key=" + VAULT_KEY_B64,
                        "--spring.datasource.url=jdbc:h2:mem:failfast-unreachable"))
        .as("hosted profile with unreachable issuer must refuse to start")
        .satisfies(
            t ->
                assertThat(causes(t))
                    .as("startup failure must be an OIDC discovery failure")
                    .anyMatch(
                        e ->
                            e.getMessage() != null
                                && e.getMessage().contains("Issuer")));
  }
}
