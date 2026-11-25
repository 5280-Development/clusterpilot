package io.github.fifty280.cluster.pilot.hosted.authz;

import io.github.fifty280.cluster.pilot.hosted.HostedPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.UriUtils;

/**
 * REQ-014.6 — HTTP-layer authorization for every cluster-scoped route under
 * {@code /api/clusters/{ctx}/**}: the context named in the path must belong
 * to the caller's merged visible set (personal vault + permitted shared
 * clusters via {@code HostedCredentialSource}, which resolves through
 * {@code VisibilityService.visibleClusterIds} for the registry leg).
 *
 * <p>Denial is a flat {@code 404} — an invisible context is indistinguishable
 * from an unknown one, so existence is not leaked (same convention as the
 * credential sources). The check is the caller's visible <i>name</i> set:
 * two users may legitimately hold same-named contexts, and each passes the
 * check for their own name — the per-owner connection map downstream keeps
 * the sessions themselves isolated.
 *
 * <p>Context extraction mirrors {@code MutationPolicyInterceptor}: the
 * decoded segment after {@code /api/clusters/} on the matched request path —
 * never a URI-template variable name — so a mapping naming the variable
 * {@code {ctx}} or anything else stays covered. Requests with no context
 * segment (e.g. {@code GET /api/clusters}) pass through.
 */
@Component
@Profile("hosted")
public class ClusterAuthorizationInterceptor implements HandlerInterceptor {

  private static final String CLUSTERS_ROOT = "/api/clusters/";

  private final VisibleContextCache visibleContexts;

  public ClusterAuthorizationInterceptor(VisibleContextCache visibleContexts) {
    this.visibleContexts = visibleContexts;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler)
      throws Exception {
    String context = connectionContext(request);
    if (context == null) {
      return true;
    }
    // Same TTL-bounded merged set the WS delivery check uses — an
    // unauthenticated caller resolves no principal and sees an empty set.
    String subject = HostedPrincipal.currentName().orElse(null);
    if (subject != null
        && visibleContexts.namesFor(subject, HostedPrincipal.groupClaims()).contains(context)) {
      return true;
    }
    response.sendError(HttpStatus.NOT_FOUND.value());
    return false;
  }

  /**
   * The context segment for {@code /api/clusters/{…}/…} requests: the
   * decoded path segment after {@code /api/clusters/} on the matched request
   * path, falling back to the leftmost URI-template variable of the matched
   * pattern. Identical semantics to
   * {@code MutationPolicyInterceptor#connectionContext}.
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
