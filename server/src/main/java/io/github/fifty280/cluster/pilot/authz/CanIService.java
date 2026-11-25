package io.github.fifty280.cluster.pilot.authz;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.fabric8.kubernetes.api.model.authorization.v1.ResourceAttributesBuilder;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReview;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReviewBuilder;
import io.fabric8.kubernetes.api.model.authorization.v1.SubjectAccessReviewStatus;
import org.springframework.stereotype.Service;

/**
 * REQ-906 — RBAC introspection, the {@code kubectl auth can-i} equivalent.
 *
 * <p>{@link #canI} POSTs a {@code SelfSubjectAccessReview} to the connected
 * context's API server through the session's {@link
 * io.fabric8.kubernetes.client.KubernetesClient}; the API server evaluates the
 * caller's own permissions and answers with a verdict that is passed through
 * verbatim as {@link CanIVerdict}.
 *
 * <p>Reads are policy-free: the endpoint is a GET under {@code
 * /api/clusters/**}, so {@code MutationPolicyInterceptor} never engages and
 * hosted mode's context-scope interceptor authorizes the caller before this
 * code runs. The review is self-subject — it can only ever ask "may <em>I</em>
 * do this", never about another principal.
 */
@Service
public class CanIService {

  private final ClusterConnectionManager connections;

  public CanIService(ClusterConnectionManager connections) {
    this.connections = connections;
  }

  /** The request cannot be fulfilled as asked (missing verb/resource) — 400. */
  public static class InvalidCanIRequestException extends RuntimeException {
    public InvalidCanIRequestException(String message) {
      super(message);
    }
  }

  /**
   * The SSAR verdict verbatim: {@code allowed} plus the optional {@code
   * reason}/{@code evaluationError} the API server returned (omitted when
   * absent). {@code denied} is not surfaced — like kubectl, a denial is
   * reported as {@code allowed: false} with its reason.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record CanIVerdict(boolean allowed, String reason, String evaluationError) {}

  /**
   * POSTs a SelfSubjectAccessReview for {@code verb} on {@code resource}
   * (plus the optional subresource/namespace/name) to {@code context}'s
   * cluster and returns the verdict.
   *
   * @throws InvalidCanIRequestException {@code verb} or {@code resource}
   *     missing/blank
   * @throws UnknownConnectionException no managed connection for the context
   * @throws io.fabric8.kubernetes.client.KubernetesClientException the API
   *     server rejected the review — surfaced by the controller verbatim
   *     for standard 4xx, as 502 otherwise
   */
  public CanIVerdict canI(
      String context,
      String verb,
      String resource,
      String subresource,
      String namespace,
      String name) {
    if (verb == null || verb.isBlank()) {
      throw new InvalidCanIRequestException("verb is required");
    }
    if (resource == null || resource.isBlank()) {
      throw new InvalidCanIRequestException("resource is required");
    }
    ClusterSession session =
        connections
            .session(context)
            .orElseThrow(() -> new UnknownConnectionException(context));
    SelfSubjectAccessReview review =
        new SelfSubjectAccessReviewBuilder()
            .withNewSpec()
            .withResourceAttributes(
                new ResourceAttributesBuilder()
                    .withVerb(verb)
                    .withResource(resource)
                    .withSubresource(blankToNull(subresource))
                    .withNamespace(blankToNull(namespace))
                    .withName(blankToNull(name))
                    .build())
            .endSpec()
            .build();
    SelfSubjectAccessReview answered =
        session.client().authorization().v1().selfSubjectAccessReview().create(review);
    SubjectAccessReviewStatus status = answered != null ? answered.getStatus() : null;
    return new CanIVerdict(
        status != null && Boolean.TRUE.equals(status.getAllowed()),
        status != null ? status.getReason() : null,
        status != null ? status.getEvaluationError() : null);
  }

  /** An empty query parameter means "not constrained" — omitted from the review. */
  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }
}
