package io.github.fifty280.cluster.pilot;

import java.io.PrintStream;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringBootVersion;
import org.springframework.boot.ansi.AnsiColor;
import org.springframework.boot.ansi.AnsiOutput;
import org.springframework.core.SpringVersion;
import org.springframework.core.env.Environment;

/**
 * The launcher banner: the ClusterPilot logotype plus a single info line
 * carrying the application name (spring.application.name), application
 * version (jar manifest Implementation-Version, "dev" outside the
 * packaged jar), the Spring Framework version, the Spring Boot
 * version, and the Java version — all resolved programmatically so
 * the values can never drift from the artifacts actually on the
 * classpath.
 *
 * The whole banner is centered on the detected terminal width so it
 * reads correctly at any window size: clusterpilot.banner.width (explicit
 * override) → COLUMNS → `stty size`/`tput cols` → no padding when the
 * width is unknowable (piped output, service supervisors, IDEs).
 */
final class ClusterPilotBanner implements Banner {

  private static final String ART =
      """
       ██████╗██╗     ██╗   ██╗███████╗████████╗███████╗██████╗
      ██╔════╝██║     ██║   ██║██╔════╝╚══██╔══╝██╔════╝██╔══██╗
      ██║     ██║     ██║   ██║███████╗   ██║   █████╗  ██████╔╝
      ██║     ██║     ██║   ██║╚════██║   ██║   ██╔══╝  ██╔══██╗
      ╚██████╗███████╗╚██████╔╝███████║   ██║   ███████╗██║  ██║
       ╚═════╝╚══════╝ ╚═════╝ ╚══════╝   ╚═╝   ╚══════╝╚═╝  ╚═╝
      ██████╗ ██╗██╗      ██████╗ ████████╗
      ██╔══██╗██║██║     ██╔═══██╗╚══██╔══╝
      ██████╔╝██║██║     ██║   ██║   ██║
      ██╔═══╝ ██║██║     ██║   ██║   ██║
      ██║     ██║███████╗╚██████╔╝   ██║
      ╚═╝     ╚═╝╚══════╝ ╚═════╝    ╚═╝
      """;

  @Override
  public void printBanner(
      Environment environment, Class<?> sourceClass, PrintStream out) {
    final String name =
        environment.getProperty("spring.application.name", "clusterpilot");
    final String version = resolveVersion(sourceClass);
    final int width = terminalWidth(environment);

    final String art = AnsiOutput.toString(AnsiColor.BRIGHT_CYAN, ART);
    // Center the art as a rigid block: one pad derived from the widest
    // line, applied uniformly. Centering each line independently shifts
    // shorter rows right, skewing the letter columns.
    // ART's trailing newline splits into an empty tail — pad only
    // non-empty lines.
    final String[] artLines = art.split("\n", -1);
    int widest = 0;
    for (final String line : artLines) {
      widest = Math.max(widest, printableLength(line));
    }
    final int pad = width > widest ? (width - widest) / 2 : 0;
    for (final String line : artLines) {
      out.println(line.isEmpty() ? line : " ".repeat(pad) + line);
    }

    final String info =
        " :: " + name + " " + version
            + " :: Spring " + SpringVersion.getVersion()
            + " :: Spring Boot " + SpringBootVersion.getVersion()
            + " :: Java " + Runtime.version()
            + " ::";
    out.println(
        center(
            AnsiOutput.toString(
                AnsiColor.BRIGHT_GREEN, info, AnsiColor.DEFAULT),
            width));
    out.println();
  }

  /**
   * Left-pads `line` so its visible center lands on `width`/2.
   * `width <= 0` (undetectable) or a line already wider than the
   * terminal returns the line unchanged — ANSI codes are counted as
   * zero-width via a light-weight strip.
   */
  static String center(final String line, final int width) {
    if (width <= 0) {
      return line;
    }
    final int len = printableLength(line);
    if (len >= width) {
      return line;
    }
    return " ".repeat((width - len) / 2) + line;
  }

  /** Visible length: ANSI CSI sequences (`ESC [ … m`) count as zero. */
  private static int printableLength(final String line) {
    final String stripped = line.replaceAll("\\u001B\\[[0-9;]*m", "");
    return stripped.codePointCount(0, stripped.length());
  }

  private static int terminalWidth(final Environment environment) {
    final Integer explicit =
        environment.getProperty("clusterpilot.banner.width", Integer.class);
    if (explicit != null) {
      return explicit;
    }
    final Integer columns =
        environment.getProperty("COLUMNS", Integer.class);
    if (columns != null) {
      return columns;
    }
    return sttyWidth();
  }

  /**
   * Asks the controlling terminal directly for its column count.
   * `stty size` reads `/dev/tty`, so this still works when stdin is
   * piped or detached; `tput cols` covers systems without stty. Any
   * failure (no tty, no tools, timeout) returns -1 → no centering.
   */
  private static int sttyWidth() {
    try {
      final Process p =
          new ProcessBuilder(
                  "sh",
                  "-c",
                  "stty size < /dev/tty 2>/dev/null || tput cols 2>/dev/null")
              .start();
      final String out =
          new String(
                  p.getInputStream().readAllBytes(),
                  java.nio.charset.StandardCharsets.UTF_8)
              .trim();
      p.waitFor(500, TimeUnit.MILLISECONDS);
      p.destroyForcibly();
      if (out.isEmpty()) {
        return -1;
      }
      // "stty size" prints "<rows> <cols>"; "tput cols" just "<cols>".
      final String[] parts = out.split("\\s+");
      return Integer.parseInt(parts[parts.length - 1]);
    } catch (final Exception e) {
      return -1;
    }
  }

  private static String resolveVersion(Class<?> sourceClass) {
    final String v = sourceClass.getPackage().getImplementationVersion();
    return v != null ? "v" + v : "(dev)";
  }
}
