package io.github.fifty280.cluster.pilot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ClusterPilotApplication {

  static {
    // Fabric8's kubernetes-httpclient-vertx pulls Netty 4.1, whose
    // PlatformDependent0 calls sun.misc.Unsafe::allocateMemory — terminally
    // deprecated on JDK 24+, so every launch prints a JVM WARNING. Setting
    // io.netty.noUnsafe before Netty class-load makes it skip Unsafe
    // entirely (falls back to java.nio paths — no functional loss for an
    // HTTP/WS client) and the warning never fires. An explicit
    // -Dio.netty.noUnsafe is honored as the operator's own choice.
    if (System.getProperty("io.netty.noUnsafe") == null) {
      System.setProperty("io.netty.noUnsafe", "true");
    }
  }

  public static void main(String[] args) {
    final SpringApplication app =
        new SpringApplication(ClusterPilotApplication.class);
    app.setBanner(new ClusterPilotBanner());
    app.run(args);
  }
}
