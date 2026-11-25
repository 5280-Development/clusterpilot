package io.github.fifty280.cluster.pilot.log.dto;

import java.time.Instant;
import java.util.List;

/**
 * REQ-205.1 — response of {@code GET /api/clusters/{ctx}/logs/histogram}:
 * per-bucket log-line counts over the requested {@code [since, until]}
 * range, plus an honest {@code truncated} flag when the read bound (line
 * cap or request timeout) cut coverage short.
 *
 * @param target the resolved {@code <kind>/<name>} target echo
 * @param namespace the target namespace echo
 * @param since the effective range start (echoed)
 * @param until the effective range end (echoed)
 * @param bucketMillis bucket width in milliseconds — bucket {@code i}
 *     covers {@code [since + i*bucketMillis, since + (i+1)*bucketMillis)}
 * @param truncated {@code true} when the line cap or the request timeout
 *     kept some in-range lines from being read — the counts then cover a
 *     prefix of the range only
 * @param buckets ordered {@code {bucketStart, count}} pairs, one per
 *     requested bucket
 */
public record LogHistogram(
    String target,
    String namespace,
    Instant since,
    Instant until,
    long bucketMillis,
    boolean truncated,
    List<Bucket> buckets) {

  /** One histogram cell: lines whose timestamp falls inside its span. */
  public record Bucket(Instant bucketStart, long count) {}
}
