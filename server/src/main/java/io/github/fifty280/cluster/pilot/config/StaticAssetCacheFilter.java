package io.github.fifty280.cluster.pilot.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Per-path cache policy for the embedded SPA (REQ-001.4 hardening).
 *
 * <p>Spring Security's default headers stamp {@code Cache-Control: no-cache}
 * on every response — correct for the HTML shell (it must revalidate so new
 * deploys are picked up) but wasteful for content-hashed bundles, which are
 * immutable by construction and get re-downloaded on every page load.
 *
 * <p>This filter wraps the response and rewrites the {@code Cache-Control}
 * value <em>at write time</em>: non-backend requests whose path carries a file
 * extension (hashed {@code .js}/{@code .css}/fonts/images) get
 * {@code public, max-age=31536000, immutable}; everything else — HTML shell
 * paths, API, actuator, ws — passes the original value through untouched.
 * Rewriting on write wins over security's on-commit header writer, so the
 * filter must run ahead of the security chain (highest precedence).
 */
public class StaticAssetCacheFilter extends OncePerRequestFilter {

  /** Backend prefixes never given the immutable asset policy. */
  private static final String[] BACKEND_PREFIXES = {"api/", "actuator/", "ws/"};

  private static final String IMMUTABLE = "public, max-age=31536000, immutable";

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    String method = request.getMethod();
    return !("GET".equals(method) || "HEAD".equals(method));
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    chain.doFilter(request, new CacheControlRewriteResponse(request, response));
  }

  /** Response wrapper that substitutes the immutable policy for asset paths. */
  private static final class CacheControlRewriteResponse extends HttpServletResponseWrapper {

    private final boolean assetPath;

    CacheControlRewriteResponse(HttpServletRequest request, HttpServletResponse response) {
      super(response);
      this.assetPath = isAssetPath(request.getRequestURI());
    }

    private static boolean isAssetPath(String uri) {
      String path = uri.startsWith("/") ? uri.substring(1) : uri;
      for (String prefix : BACKEND_PREFIXES) {
        if (path.startsWith(prefix)) {
          return false;
        }
      }
      int lastSegment = path.lastIndexOf('/');
      String segment = lastSegment < 0 ? path : path.substring(lastSegment + 1);
      return segment.contains(".");
    }

    @Override
    public void setHeader(String name, String value) {
      super.setHeader(name, rewrite(name, value));
    }

    @Override
    public void addHeader(String name, String value) {
      super.addHeader(name, rewrite(name, value));
    }

    private String rewrite(String name, String value) {
      return assetPath && "Cache-Control".equalsIgnoreCase(name) ? IMMUTABLE : value;
    }
  }
}
