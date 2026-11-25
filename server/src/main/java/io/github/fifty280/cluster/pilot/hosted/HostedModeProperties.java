package io.github.fifty280.cluster.pilot.hosted;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * REQ-001.3 — explicit hosted-mode configuration. Every required property is
 * validated at bind time, so a hosted process started without working OIDC
 * configuration fails fast instead of coming up unprotected.
 */
@ConfigurationProperties(prefix = "clusterpilot.hosted")
@Validated
public record HostedModeProperties(

    /**
     * OIDC issuer URI (e.g. {@code https://idp.example.com/realms/clusterpilot}).
     * Used for discovery — both the OIDC client registration and the JWT
     * resource server fetch metadata from it at startup, so an unreachable or
     * misconfigured issuer also fails boot.
     */
    @NotBlank String issuerUri,

    /** OAuth2 client id registered for this application at the issuer. */
    @NotBlank String clientId,

    /** OAuth2 client secret. */
    @NotBlank String clientSecret,

    /**
     * Origins permitted to open WebSocket connections (Origin-header check).
     * Comma-separated; required so hosted deployments make an explicit choice.
     */
    @NotEmpty List<String> allowedOrigins,

    /**
     * Optional expected JWT {@code aud} value for bearer-token validation.
     * When blank, audience is not checked (issuer + expiry + signature still are).
     */
    String audience,

    /**
     * REQ-014.5 — {@code groups}/{@code roles} claim value that marks a
     * principal as a cluster-registry administrator (shared-cluster CRUD).
     * Defaults to {@code admin} in {@code application-hosted.yml}.
     */
    String adminRole,

    /**
     * REQ-014.6 — TTL of the per-principal visible-context-name cache
     * ({@code VisibleContextCache}) that keeps {@code authorizeDelivery} and
     * {@code ClusterAuthorizationInterceptor} from re-resolving the merged
     * visibility set (JPA + AES-GCM + kubeconfig parse per record) on every
     * WS frame / HTTP request. Bounds revocation staleness: a revoked
     * context may keep passing the delivery check for at most this long.
     * Defaults to {@code 5s}.
     */
    @DefaultValue("5s") Duration authorizationCacheTtl) {}
