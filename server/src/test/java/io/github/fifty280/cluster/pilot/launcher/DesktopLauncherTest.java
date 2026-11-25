package io.github.fifty280.cluster.pilot.launcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

/**
 * Unit coverage for {@link DesktopLauncher#resolvePort} — the
 * advertised-port-vs-bound-port contract: whatever the launcher logs and
 * browses to must be what Spring actually binds. Spring's
 * {@code SimpleCommandLinePropertySource} only honors {@code --name=value},
 * so the space-separated {@code --server.port <v>} form must be normalized
 * before the args reach {@code SpringApplication.run}.
 */
class DesktopLauncherTest {

  @Test
  void equalsFormPassesThroughUnchanged() {
    DesktopLauncher.Launch launch =
        DesktopLauncher.resolvePort(new String[] {"--server.port=9090"});

    assertThat(launch.port()).isEqualTo(9090);
    assertThat(launch.springArgs()).containsExactly("--server.port=9090");
  }

  @Test
  void spaceFormIsNormalizedToEqualsForm() {
    DesktopLauncher.Launch launch =
        DesktopLauncher.resolvePort(new String[] {"--server.port", "9090"});

    assertThat(launch.port()).isEqualTo(9090);
    // Spring must see the = form — a bare "--server.port" would bind an
    // empty value and the "9090" token would be dropped as a non-option arg.
    assertThat(launch.springArgs()).containsExactly("--server.port=9090");
  }

  @Test
  void spaceFormNormalizationPreservesSurroundingArgs() {
    DesktopLauncher.Launch launch = DesktopLauncher.resolvePort(
        new String[] {"--debug", "--server.port", "9090", "--trace"});

    assertThat(launch.port()).isEqualTo(9090);
    assertThat(launch.springArgs())
        .containsExactly("--debug", "--server.port=9090", "--trace");
  }

  @Test
  void equalsFormZeroIsRewrittenToAConcreteFreePort() {
    DesktopLauncher.Launch launch =
        DesktopLauncher.resolvePort(new String[] {"--server.port=0"});

    assertThat(launch.port()).isPositive();
    assertThat(launch.springArgs())
        .containsExactly("--server.port=" + launch.port());
  }

  @Test
  void spaceFormZeroIsRewrittenToASingleEqualsArg() {
    DesktopLauncher.Launch launch =
        DesktopLauncher.resolvePort(new String[] {"--server.port", "0"});

    assertThat(launch.port()).isPositive();
    assertThat(launch.springArgs())
        .containsExactly("--server.port=" + launch.port());
  }

  @Test
  void trailingBareServerPortIsRejected() {
    // A value-less trailing "--server.port" must not silently fall through:
    // Spring would bind server.port="" (→ null → 8080) while the launcher
    // advertised the env/free port — the exact drift this guard exists for.
    assertThatIllegalArgumentException()
        .isThrownBy(() -> DesktopLauncher.resolvePort(new String[] {"--server.port"}))
        .withMessageContaining("--server.port");
  }

  @Test
  void nonNumericSpaceFormValueIsRejected() {
    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> DesktopLauncher.resolvePort(new String[] {"--server.port", "abc"}));
  }
}
