package io.github.fifty280.cluster.pilot.hosted.authz;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * REQ-014.6 — registers {@link ClusterAuthorizationInterceptor} on every
 * route under {@code /api/clusters/**} in hosted mode. Per-user scoping of
 * {@code /api/contexts} results already happens inside the composite
 * credential source (each leg resolves the caller's principal), so that
 * endpoint needs no interceptor.
 */
@Configuration
@Profile("hosted")
public class HostedWebConfig implements WebMvcConfigurer {

  private final ClusterAuthorizationInterceptor interceptor;

  public HostedWebConfig(ClusterAuthorizationInterceptor interceptor) {
    this.interceptor = interceptor;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(interceptor).addPathPatterns("/api/clusters/**");
  }
}
