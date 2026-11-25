package io.github.fifty280.cluster.pilot.config;

import io.github.fifty280.cluster.pilot.watch.WatchHub;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * REQ-003.1 — registers {@link WatchHub} at {@code /ws}.
 *
 * <p>All {@link HandshakeInterceptor} beans in the context are registered on
 * the handshake — this is the auth extension point: hosted mode contributes
 * an interceptor (e.g. propagating the authenticated principal into the
 * session attributes) without editing this class.
 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

  private final WatchHub watchHub;
  private final List<HandshakeInterceptor> interceptors;
  private final String[] allowedOriginPatterns;

  public WebSocketConfig(
      WatchHub watchHub,
      ObjectProvider<HandshakeInterceptor> interceptors,
      @Value("${clusterpilot.ws.allowed-origin-patterns:*}") String allowedOriginPatterns) {
    this.watchHub = watchHub;
    this.interceptors = interceptors.orderedStream().toList();
    this.allowedOriginPatterns = allowedOriginPatterns.split(",");
  }

  @Override
  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    registry
        .addHandler(watchHub, "/ws")
        .addInterceptors(interceptors.toArray(new HandshakeInterceptor[0]))
        .setAllowedOriginPatterns(allowedOriginPatterns);
  }
}
