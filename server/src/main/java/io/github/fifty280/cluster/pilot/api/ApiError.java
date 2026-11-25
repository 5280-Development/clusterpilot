package io.github.fifty280.cluster.pilot.api;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Documentation schema for error responses. The API surfaces failures
 * via {@code ResponseStatusException}, which Spring Boot serializes
 * through its standard error payload (RFC-7807 problem details are not
 * enabled), so every non-2xx body takes this shape.
 */
@Schema(
    name = "ApiError",
    description =
        "Spring Boot standard error payload — the body of every non-2xx"
            + " response emitted by this API.")
public record ApiError(
    @Schema(
            description = "ISO-8601 timestamp of the failure",
            example = "2026-11-21T05:00:00.000+00:00")
        String timestamp,
    @Schema(description = "HTTP status code", example = "404") int status,
    @Schema(
            description = "HTTP reason phrase",
            example = "Not Found")
        String error,
    @Schema(
            description = "Failure detail (the exception's reason)",
            example = "unknown context 'prod'")
        String message,
    @Schema(
            description = "Request path that produced the error",
            example = "/api/clusters/prod/connect")
        String path) {}
