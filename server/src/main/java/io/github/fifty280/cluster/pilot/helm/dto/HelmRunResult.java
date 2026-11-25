package io.github.fifty280.cluster.pilot.helm.dto;

/**
 * REQ-106.2 — outcome of one helm subprocess invocation.
 *
 * @param exitCode process exit code; {@code -1} when the process never
 *     produced an exit status (spawn failure or the caller was cancelled)
 * @param stderr everything the process wrote to stderr, verbatim (may be
 *     empty, never null)
 * @param success exit code was zero and the run was neither timed out nor
 *     cancelled
 * @param timedOut the operation timeout elapsed and the subprocess was killed
 */
public record HelmRunResult(int exitCode, String stderr, boolean success, boolean timedOut) {}
