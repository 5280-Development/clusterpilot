package io.github.fifty280.cluster.pilot.action;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.fifty280.cluster.pilot.action.ProtectedContextGuard.PolicyError;
import io.github.fifty280.cluster.pilot.action.ProtectedContextGuard.Verdict;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.UriUtils;

/**
 * REQ-011.1 — HTTP-layer enforcement of the mutation policy. Registered on
 * {@code /api/clusters/**} by {@link PolicyWebConfig} (lifecycle endpoints
 * excluded), this guards existing <em>and future</em> mutating endpoints —
 * patch, delete, scale, restart, YAML apply — uniformly, without their code
 * needing to know about the policy.
 *
 * <p>A request is mutating by HTTP method (POST/PUT/PATCH/DELETE). Safe
 * methods always pass. The target connection is read from the request
 * <em>path</em> — the segment after {@code /api/clusters/} — never from a URI
 * template variable name, so the guard cannot be bypassed by a mapping that
 * names the variable something other than {@code context} (e.g. the actions
 * endpoints' {@code {ctx}}). Requests with no connection segment, or for a
 * context with no managed session, pass through — there is no declared
 * protection to enforce, and the endpoint itself answers (typically 404).
 */
@Component
public class MutationPolicyInterceptor implements HandlerInterceptor {

  private static final Set<String> MUTATING_METHODS =
      Set.of("POST", "PUT", "PATCH", "DELETE");

  /** Route root this interceptor is registered on (see {@link PolicyWebConfig}). */
  private static final String CLUSTERS_ROOT = "/api/clusters/";

  private final ClusterConnectionManager connections;
  private final ProtectedContextGuard guard;
  private final ObjectMapper objectMapper;

  public MutationPolicyInterceptor(
      ClusterConnectionManager connections,
      ProtectedContextGuard guard,
      ObjectMapper objectMapper) {
    this.connections = connections;
    this.guard = guard;
    this.objectMapper = objectMapper;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler)
      throws Exception {
    if (!MUTATING_METHODS.contains(request.getMethod())) {
      return true;
    }
    String context = connectionContext(request);
    if (context == null) {
      return true;
    }
    Optional<ClusterSession> session = connections.session(context);
    if (session.isEmpty()) {
      return true;
    }
    Verdict verdict =
        guard.verdict(session.get(), request.getHeader(ProtectedContextGuard.GRANT_HEADER));
    if (verdict.allowed()) {
      return true;
    }
    response.setStatus(HttpStatus.FORBIDDEN.value());
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    objectMapper.writeValue(
        response.getWriter(),
        new PolicyError(
            "mutation_denied",
            verdict.code(),
            context,
            session.get().protection().name(),
            verdict.message()));
    return false;
  }

  /**
   * The target connection key for {@code /api/clusters/{…}/…} requests.
   *
   * <p>Primary source: the matched request path
   * ({@link HandlerMapping#PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE}) — the
   * decoded segment immediately after {@code /api/clusters/}. Fallback: the
   * <em>leftmost</em> URI-template variable of the matched pattern, which is
   * the connection segment on every guarded route regardless of its declared
   * name. Neither depends on a literal {@code {context}} variable name, so
   * endpoints declaring {@code {ctx}} (IMPL-actions-endpoints) or any other
   * name remain guarded.
   */
  private static String connectionContext(HttpServletRequest request) {
    Object path =
        request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE);
    if (path instanceof String p && p.startsWith(CLUSTERS_ROOT)) {
      String rest = p.substring(CLUSTERS_ROOT.length());
      int slash = rest.indexOf('/');
      String segment = slash < 0 ? rest : rest.substring(0, slash);
      if (!segment.isEmpty()) {
        return UriUtils.decode(segment, StandardCharsets.UTF_8);
      }
    }
    Object variables =
        request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    if (variables instanceof Map<?, ?> map && !map.isEmpty()) {
      Object leftmost = map.values().iterator().next();
      if (leftmost instanceof String s) {
        return s;
      }
    }
    return null;
  }
}
