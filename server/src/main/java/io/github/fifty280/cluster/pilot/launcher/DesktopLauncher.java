package io.github.fifty280.cluster.pilot.launcher;

import io.github.fifty280.cluster.pilot.ClusterPilotApplication;
import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * REQ-403.2 (ConOps §3.3) — entry point of the packaged desktop app. The
 * release profile's parameterized {@code --main-class} points here
 * ({@code clusterpilot.release.main-class}), so launching the installed app:
 *
 * <ol>
 *   <li>resolves a loopback port — honors {@code --server.port} (arg),
 *       {@code server.port} (system property), {@code SERVER_PORT}/{@code PORT}
 *       (env), else picks a free port and passes {@code --server.port=} into
 *       the Spring args so the UI URL is known up front;</li>
 *   <li>boots the identical {@link ClusterPilotApplication} context a plain
 *       {@code java -jar} run would start (local mode: loopback bind,
 *       {@code $KUBECONFIG}/{@code ~/.kube/config}, {@code ~/.clusterpilot}
 *       store);</li>
 *   <li>once {@code /api/health} answers, opens {@code http://localhost:<port>}
 *       in the system default browser — headless environments (CI smoke
 *       checks, {@code java.awt.headless=true}) degrade to logging the URL
 *       instead of failing;</li>
 *   <li>exits cleanly at end of session: SIGTERM/SIGINT run the shutdown hook
 *       closing the Spring context (Spring Boot registers its own hook too;
 *       {@code close()} is idempotent), and where the OS delivers app-quit
 *       events to jpackage apps (macOS), an AWT {@code Desktop} quit handler
 *       closes the context before quitting. On platforms without a desktop
 *       quit event the documented path is the same signal hook — closing the
 *       last window of a browser-based UI has no OS-level meaning, so the
 *       process lifecycle is owned by the session manager/signal, exactly as
 *       it is for {@code java -jar} today.</li>
 * </ol>
 *
 * <p>This is an ADDITIONAL entry point — {@code java -jar clusterpilot.jar} still
 * runs {@link ClusterPilotApplication#main} unchanged; the launcher only wraps the
 * packaged-desktop lifecycle (port + browser + quit), never server semantics.
 */
public final class DesktopLauncher {

  private static final Logger log = LoggerFactory.getLogger(DesktopLauncher.class);

  /** Bounded wait for the health endpoint before browsing/logging anyway. */
  private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(30);

  private static final Duration HEALTH_REQUEST_TIMEOUT = Duration.ofSeconds(2);

  private static final Duration HEALTH_POLL_INTERVAL = Duration.ofMillis(250);

  private DesktopLauncher() {}

  public static void main(String[] args) throws Exception {
    Launch launch = resolvePort(args);
    log.info("Starting ClusterPilot desktop session on http://localhost:{}", launch.port());

    ConfigurableApplicationContext context =
        SpringApplication.run(ClusterPilotApplication.class, launch.springArgs());

    installQuitHandler(context);
    // SIGTERM/SIGINT path: Spring Boot registers its own context shutdown hook
    // by default; this explicit hook documents the packaged launcher's contract
    // (close() is idempotent, so both firing is harmless).
    Runtime.getRuntime()
        .addShutdownHook(new Thread(context::close, "clusterpilot-shutdown"));

    String baseUrl = "http://localhost:" + launch.port();
    if (!awaitHealth(baseUrl + "/api/health")) {
      log.warn("Health endpoint did not answer within {} — opening the UI anyway",
          HEALTH_TIMEOUT);
    }
    openUi(baseUrl);
  }

  // --- port resolution -------------------------------------------------------

  /**
   * Resolved launch: the args to hand to Spring (a {@code --server.port=} arg
   * is appended whenever the port was chosen by us or requested as dynamic
   * {@code 0} from an env/property source) plus the port the UI will live on.
   */
  record Launch(String[] springArgs, int port) {}

  /**
   * Mirrors Spring's property precedence ({args > system properties > env})
   * for {@code server.port} so the launcher advertises the same port the
   * server binds. {@code application.yml} already declares
   * {@code server.port: ${PORT:8080}}, so a {@code PORT} env var needs no
   * arg appended — it is honored natively; we only append {@code --server.port}
   * for ports WE picked (free-port fallback, or {@code 0} from an env/property
   * source). An explicit {@code --server.port=0} arg is rewritten to a
   * concrete free port so the UI URL stays resolvable (the user asked for
   * "any free port" — we choose one up front instead of letting Boot pick an
   * unadvertised one).
   *
   * <p>Mirror limits (documented, not handled): only args, the
   * {@code server.port} system property and {@code SERVER_PORT}/{@code PORT}
   * env vars are visible here — {@code SPRING_APPLICATION_JSON},
   * {@code --spring.config.location} files and similar sources can still set
   * {@code server.port} invisibly to this mirror. An explicitly EMPTY value
   * ({@code SERVER_PORT=""}, {@code -Dserver.port=}) is skipped by
   * {@link #firstPort} while Spring binds it as null → 8080; both are
   * contrived misconfigurations, documented rather than mirrored.
   */
  static Launch resolvePort(String[] args) {
    List<String> springArgs = new ArrayList<>(Arrays.asList(args));

    for (int i = 0; i < springArgs.size(); i++) {
      String arg = springArgs.get(i);
      if (arg.startsWith("--server.port=")) {
        int port = parsePort(arg.substring("--server.port=".length()), arg);
        if (port == 0) {
          port = freePort();
          springArgs.set(i, "--server.port=" + port);
        }
        return new Launch(springArgs.toArray(String[]::new), port);
      }
      if (arg.equals("--server.port")) {
        // Space-separated form ("--server.port <v>"): Spring's
        // SimpleCommandLinePropertySource only binds "--name=value" — a bare
        // "--server.port" parses as an option with an EMPTY value and the
        // value token is dropped as a non-option arg, so the server would
        // bind the default while we advertise <v>. Normalize to the = form.
        // A trailing bare "--server.port" (no value) is rejected outright:
        // letting it through would make Spring bind server.port="" (null →
        // 8080) while the launcher advertised the env/free-port fallback.
        if (i + 1 >= springArgs.size()) {
          throw new IllegalArgumentException(
              "--server.port requires a value "
                  + "(--server.port=<port> or --server.port <port>)");
        }
        int port = parsePort(springArgs.get(i + 1), "--server.port <value>");
        if (port == 0) {
          port = freePort();
        }
        springArgs.set(i, "--server.port=" + port);
        springArgs.remove(i + 1);
        return new Launch(springArgs.toArray(String[]::new), port);
      }
    }

    Integer configured = firstPort(
        System.getProperty("server.port"),
        System.getenv("SERVER_PORT"),
        System.getenv("PORT"));
    if (configured != null && configured > 0) {
      // Already honored natively by Spring — nothing to append.
      return new Launch(springArgs.toArray(String[]::new), configured);
    }

    int free = freePort();
    springArgs.add("--server.port=" + free);
    return new Launch(springArgs.toArray(String[]::new), free);
  }

  /** First non-blank value parsed as a port; {@code null} when none set. */
  private static Integer firstPort(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) {
        return parsePort(value.trim(), "server.port/PORT source");
      }
    }
    return null;
  }

  private static int parsePort(String value, String source) {
    try {
      int port = Integer.parseInt(value);
      if (port < 0 || port > 65535) {
        throw new IllegalArgumentException(
            "Invalid port " + port + " from " + source + " — expected 0..65535");
      }
      return port;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(
          "Invalid port '" + value + "' from " + source + " — expected 0..65535", e);
    }
  }

  private static int freePort() {
    try (ServerSocket socket =
        new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new IllegalStateException("No free loopback port available", e);
    }
  }

  // --- health gate + browser ---------------------------------------------------

  /**
   * Polls {@code GET <healthUrl>} until it answers 200 or the bounded timeout
   * elapses. {@code SpringApplication.run} returns after the web server has
   * started, so in practice the first probe succeeds — the loop only covers
   * slow first-request warmup.
   */
  private static boolean awaitHealth(String healthUrl) throws InterruptedException {
    HttpClient client = HttpClient.newBuilder()
        .connectTimeout(HEALTH_REQUEST_TIMEOUT)
        .build();
    HttpRequest request = HttpRequest.newBuilder()
        .uri(URI.create(healthUrl))
        .GET()
        .timeout(HEALTH_REQUEST_TIMEOUT)
        .build();
    long deadline = System.nanoTime() + HEALTH_TIMEOUT.toNanos();
    while (System.nanoTime() < deadline) {
      try {
        if (client.send(request, HttpResponse.BodyHandlers.discarding())
                .statusCode() == 200) {
          return true;
        }
      } catch (IOException e) {
        // Not answering yet — keep polling until the bounded timeout.
      }
      Thread.sleep(HEALTH_POLL_INTERVAL.toMillis());
    }
    return false;
  }

  /**
   * Opens the UI in the system default browser where a desktop is present;
   * headless/unsupported environments log the URL instead — the smoke check
   * runs {@code -Djava.awt.headless=true} and must not crash here.
   */
  private static void openUi(String baseUrl) {
    if (GraphicsEnvironment.isHeadless()
        || !Desktop.isDesktopSupported()
        || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
      log.info("ClusterPilot UI available at {} — open it in your browser", baseUrl);
      return;
    }
    try {
      Desktop.getDesktop().browse(URI.create(baseUrl));
      log.info("Opened {} in the system default browser", baseUrl);
    } catch (IOException | SecurityException e) {
      log.warn("Could not open a browser — ClusterPilot UI available at {}", baseUrl, e);
    }
  }

  /**
   * Where the OS delivers an app-quit event to a jpackage launcher (macOS),
   * closes the Spring context and lets the quit proceed. Platforms without
   * {@code APP_QUIT_HANDLER} support rely on the documented signal path —
   * SIGTERM/SIGINT run the shutdown hook closing the same context.
   */
  private static void installQuitHandler(ConfigurableApplicationContext context) {
    if (GraphicsEnvironment.isHeadless() || !Desktop.isDesktopSupported()) {
      return;
    }
    try {
      Desktop desktop = Desktop.getDesktop();
      if (desktop.isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
        desktop.setQuitHandler((event, response) -> {
          log.info("OS quit requested — closing ClusterPilot");
          context.close();
          response.performQuit();
        });
      }
    } catch (UnsupportedOperationException | SecurityException e) {
      log.debug("No desktop quit handler on this platform — signal hook covers shutdown", e);
    }
  }
}
