package io.github.fifty280.cluster.pilot.action;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * REQ-011.1 — registers {@link MutationPolicyInterceptor} on every route under
 * {@code /api/clusters/**}. The interceptor itself filters by HTTP method, so
 * safe reads pass and all present/future mutating endpoints (patch, delete,
 * scale, restart, YAML apply) are covered without being touched.
 *
 * <p>The connection-lifecycle endpoints are excluded: they manage the session
 * rather than mutate the cluster, and {@code unlock} in particular must remain
 * reachable while a protected connection is locked. Mutating the protection
 * flag itself is not gated — protection is a client-declared convenience guard
 * (ConOps §3), not an authorization boundary.
 */
@Configuration
public class PolicyWebConfig implements WebMvcConfigurer {

  private final MutationPolicyInterceptor interceptor;

  public PolicyWebConfig(MutationPolicyInterceptor interceptor) {
    this.interceptor = interceptor;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry
        .addInterceptor(interceptor)
        .addPathPatterns("/api/clusters/**")
        .excludePathPatterns(
            "/api/clusters/{context}/connect",
            "/api/clusters/{context}/disconnect",
            "/api/clusters/{context}/unlock",
            "/api/clusters/{context}/relock");
  }
}
