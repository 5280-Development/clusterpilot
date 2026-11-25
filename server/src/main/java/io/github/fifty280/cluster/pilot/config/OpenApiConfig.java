package io.github.fifty280.cluster.pilot.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.tags.Tag;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI document metadata — the spec is emitted at /v3/api-docs as
 * OpenAPI 3.1 (springdoc.api-docs.version=openapi_3_1) and browsable via
 * the bundled Swagger UI at /swagger-ui/index.html.
 *
 * <p>Tags here name the operation groups every controller annotates
 * with {@code @Tag}; they define the sidebar order of the generated
 * documentation. In hosted mode the spec/UI sit behind authentication
 * like every other endpoint (fail-closed).
 */
@Configuration
public class OpenApiConfig {

  @Bean
  OpenAPI clusterpilotOpenAPI() {
    return new OpenAPI()
        .info(
            new Info()
                .title("ClusterPilot API")
                .version(appVersion())
                .description(
                    """
                    Kubernetes management API backing the ClusterPilot UI.
                    Endpoints are prefixed /api. A {context} path segment
                    names a connected kubeconfig context; per-cluster
                    calls proxy to that context's Kubernetes API and can
                    fail with upstream statuses (404, 502) independent of
                    this service's own validation (400, 409).

                    Local mode binds loopback with no authentication;
                    hosted mode requires an OIDC session or Bearer JWT —
                    unauthenticated requests get 401.
                    """)
                .contact(new Contact().name("ClusterPilot"))
                .license(
                    new License().name("Proprietary — ClusterPilot")))
        .tags(
            List.of(
                new Tag().name("Health").description("Liveness probe"),
                new Tag()
                    .name("Clusters")
                    .description(
                        "Kubeconfig contexts, connections, capabilities"
                            + " and per-cluster health"),
                new Tag()
                    .name("Discovery")
                    .description(
                        "Kind registry, namespaces and resource search"),
                new Tag()
                    .name("Resources")
                    .description(
                        "Resource lists, details, YAML views and diffs"),
                new Tag()
                    .name("Actions")
                    .description(
                        "Mutations: delete, scale, rollout, policy"),
                new Tag()
                    .name("Observability")
                    .description("Metrics, log histograms and pod file transfer"),
                new Tag()
                    .name("Helm")
                    .description(
                        "Release catalog and Helm operations"),
                new Tag()
                    .name("Networking")
                    .description("Port forwards — live and saved"),
                new Tag()
                    .name("Credentials")
                    .description(
                        "Saved kubeconfigs — filesystem (local) and"
                            + " vault (hosted)"),
                new Tag()
                    .name("Admin")
                    .description(
                        "Hosted shared-cluster registry (admin role)"),
                new Tag()
                    .name("Security")
                    .description(
                        "Caller identity and RBAC introspection")));
  }

  /**
   * Every operation documents 401: in hosted mode the security chain
   * rejects unauthenticated requests before any controller runs. Local
   * mode never emits it — documented as conditional rather than omitted,
   * so hosted consumers see the complete contract on every endpoint.
   */
  @Bean
  OpenApiCustomizer hostedAuthResponses() {
    final ApiResponse unauthenticated =
        new ApiResponse()
            .description(
                "Unauthenticated — hosted mode requires an OIDC session"
                    + " cookie or Bearer JWT (never emitted in local mode)");
    return openApi ->
        openApi
            .getPaths()
            .values()
            .forEach(
                pathItem ->
                    pathItem
                        .readOperations()
                        .forEach(
                            op ->
                                op.getResponses()
                                    .computeIfAbsent("401", k -> unauthenticated)));
  }

  /**
   * The {@code /ws} WebSocket hub is not a Spring MVC mapping, so no
   * annotation can generate it — documented here as a GET upgrade
   * carrying the full frame contract in its description.
   */
  @Bean
  OpenApiCustomizer webSocketEndpoint() {
    return openApi -> {
      if (openApi.getPaths().containsKey("/ws")) {
        return;
      }
      openApi
          .getPaths()
          .addPathItem(
              "/ws",
              new PathItem()
                  .get(
                      new Operation()
                          .addTagsItem("Observability")
                          .summary("Watch/log/exec/attach WebSocket")
                          .description(
                              """
                              WebSocket upgrade (not plain HTTP GET) — the live channel
                              for watch deltas, streamed logs, exec and attach sessions.

                              Client → server: JSON control frames
                              {"type": "subscribe"|"unsubscribe", "subscription": {...}}
                              naming a channel filter (resource watch, logs, exec,
                              attach); each subscribe is gated by the subscription
                              authorizer and acked with a {"type": "subscribed"} frame.
                              Exec input and terminal resizes ride as
                              exec-input/exec-resize messages; attach stdin rides as
                              attach-input messages.

                              Server → client: typed frames — resource deltas,
                              subscribed/error acks, log lines, exec output and attach
                              stream chunks.

                              The 101 upgrade response carries no body. In hosted mode
                              the handshake requires the same OIDC session cookie or
                              Bearer JWT as HTTP endpoints; per-subscribe authorization
                              and mutation-policy checks (e.g. exec denied on read-only
                              contexts) run inside the channel.
                              """)
                          .responses(
                              new ApiResponses()
                                  .addApiResponse(
                                      "101",
                                      new ApiResponse()
                                          .description(
                                              "Switching Protocols — WebSocket"
                                                  + " upgrade accepted"))
                                  .addApiResponse(
                                      "401",
                                      new ApiResponse()
                                          .description(
                                              "Handshake rejected — hosted mode"
                                                  + " requires authentication")))));
    };
  }

  private static String appVersion() {
    final String v =
        OpenApiConfig.class.getPackage().getImplementationVersion();
    return v != null ? v : "dev";
  }
}
