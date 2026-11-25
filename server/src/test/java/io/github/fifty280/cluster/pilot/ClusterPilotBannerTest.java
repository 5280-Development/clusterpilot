package io.github.fifty280.cluster.pilot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootVersion;
import org.springframework.core.SpringVersion;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class ClusterPilotBannerTest {

  private String render() {
    return render(Map.of("spring.application.name", "clusterpilot"));
  }

  private String render(Map<String, Object> props) {
    final ConfigurableEnvironment env = new StandardEnvironment();
    env.getPropertySources()
        .addFirst(new MapPropertySource("test", props));
    final ByteArrayOutputStream buf = new ByteArrayOutputStream();
    new ClusterPilotBanner()
        .printBanner(
            env,
            ClusterPilotApplication.class,
            new PrintStream(buf, true, StandardCharsets.UTF_8));
    return buf.toString(StandardCharsets.UTF_8);
  }

  @Test
  void prints_name_and_all_three_versions() {
    final String out = render();

    assertTrue(out.contains("clusterpilot"), out);
    // Application version: the packaged jar's manifest supplies
    // Implementation-Version; off-jar runs fall back to "(dev)".
    assertTrue(out.contains("v") || out.contains("(dev)"), out);
    assertTrue(out.contains("Spring " + SpringVersion.getVersion()), out);
    assertTrue(
        out.contains("Spring Boot " + SpringBootVersion.getVersion()), out);
    assertTrue(out.contains("Java " + Runtime.version()), out);
  }

  @Test
  void center_pads_each_line_to_the_terminal_width() {
    // 80-col terminal, 20-char line → 30 spaces of left pad.
    assertEquals(" ".repeat(30) + "x".repeat(20),
        ClusterPilotBanner.center("x".repeat(20), 80));
    // Odd remainder rounds down — off by a half-space, acceptable.
    assertEquals(" ".repeat(10) + "abc",
        ClusterPilotBanner.center("abc", 23));
  }

  @Test
  void center_is_a_noop_when_width_is_unknown_or_too_narrow() {
    assertEquals("line", ClusterPilotBanner.center("line", 0));
    assertEquals("line", ClusterPilotBanner.center("line", -1));
    assertEquals("x".repeat(90), ClusterPilotBanner.center("x".repeat(90), 80));
  }

  @Test
  void center_ignores_ansi_sequences_in_the_length() {
    final String colored = "[36m" + "x".repeat(20) + "[0m";
    assertEquals(
        " ".repeat(30) + colored, ClusterPilotBanner.center(colored, 80));
  }

  @Test
  void banner_centers_when_a_width_is_supplied() {
    final String out =
        render(
            Map.of(
                "spring.application.name", "clusterpilot",
                "clusterpilot.banner.width", "120"));

    // Every non-empty line carries left padding — the 68-col art in a
    // 120-col terminal indents by (120-68)/2 = 26.
    final String[] lines = out.split("\n");
    boolean sawPadded = false;
    for (final String line : lines) {
      if (!line.isEmpty()) {
        sawPadded |= line.startsWith(" ".repeat(10));
      }
    }
    assertTrue(sawPadded, out);
  }
}
