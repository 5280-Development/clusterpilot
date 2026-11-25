package io.github.fifty280.cluster.pilot.helm;

import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/**
 * Hand-encoded {@code hapi.release.Release} fixtures — no protoc and no helm
 * binary: the same protobuf-lite wire format {@link ReleaseDecoder} walks,
 * written field-by-field. A fixture is only convincing if it matches the real
 * helm encoding, so the field numbers below mirror
 * {@code pkg/proto/hapi/release/release.proto} and
 * {@code pkg/proto/hapi/chart/chart.proto} verbatim (see the documented block
 * in {@link ReleaseDecoder}).
 */
public final class HelmFixtures {

  private HelmFixtures() {}

  /**
   * A helm storage secret: type {@code helm.sh/release.v1}, {@code owner=helm}
   * label set, {@code data.release} holding base64(gzip(proto)) — the value as
   * the Kubernetes API serves it (i.e. what {@code secret.getData()} returns).
   */
  public static Secret releaseSecret(
      String namespace,
      String name,
      int revision,
      String status,
      Instant updated,
      String chart,
      String chartVersion,
      String userValues,
      String chartValues,
      String manifest) {
    byte[] proto = releaseProto(
        namespace, name, revision, status, updated,
        chart, chartVersion, userValues, chartValues, manifest);
    return new SecretBuilder()
        .withNewMetadata()
        .withName("sh.helm.release.v1." + name + ".v" + revision)
        .withNamespace(namespace)
        .withLabels(
            Map.of(
                "owner", "helm",
                "name", name,
                "version", String.valueOf(revision)))
        .endMetadata()
        .withType("helm.sh/release.v1")
        .addToData("release", Base64.getEncoder().encodeToString(gzip(proto)))
        .build();
  }

  /** The {@code data.release} value on the wire: base64(base64(gzip(proto))). */
  public static String wireReleaseValue(
      String namespace,
      String name,
      int revision,
      String status,
      Instant updated,
      String chart,
      String chartVersion,
      String userValues,
      String chartValues,
      String manifest) {
    byte[] proto = releaseProto(
        namespace, name, revision, status, updated,
        chart, chartVersion, userValues, chartValues, manifest);
    String helmValue = Base64.getEncoder().encodeToString(gzip(proto));
    return Base64.getEncoder().encodeToString(helmValue.getBytes(StandardCharsets.UTF_8));
  }

  /** The serialized {@code hapi.release.Release} protobuf message. */
  public static byte[] releaseProto(
      String namespace,
      String name,
      int revision,
      String status,
      Instant updated,
      String chart,
      String chartVersion,
      String userValues,
      String chartValues,
      String manifest) {
    byte[] info =
        concat(
            vint(1, statusCode(status)),
            len(2, timestamp(updated.minusSeconds(300))),
            len(3, timestamp(updated)));
    byte[] metadata = concat(str(1, chart), str(4, chartVersion));
    byte[] chartMsg =
        concat(
            len(1, metadata),
            chartValues == null ? new byte[0] : len(3, str(1, chartValues)));
    byte[] config = userValues == null ? new byte[0] : str(1, userValues);
    return concat(
        name == null ? new byte[0] : str(1, name),
        len(2, info),
        len(3, chartMsg),
        config.length == 0 ? new byte[0] : len(4, config),
        manifest == null ? new byte[0] : str(5, manifest),
        vint(7, revision),
        namespace == null ? new byte[0] : str(8, namespace));
  }

  /** helm's {@code hapi.release.Status} enum ordinals. */
  static int statusCode(String status) {
    return switch (status.toLowerCase().replace('-', '_')) {
      case "deployed" -> 1;
      case "deleted" -> 2;
      case "superseded" -> 3;
      case "failed" -> 4;
      case "deleting" -> 5;
      case "pending_install" -> 6;
      case "pending_upgrade" -> 7;
      case "pending_rollback" -> 8;
      case "uninstalling" -> 9;
      default -> 0;
    };
  }

  // ---- minimal protobuf wire writers --------------------------------------

  static byte[] tag(int field, int wire) {
    return varint(((long) field << 3) | wire);
  }

  static byte[] varint(long v) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    long x = v;
    while ((x & ~0x7fL) != 0) {
      out.write((int) (x & 0x7f) | 0x80);
      x >>>= 7;
    }
    out.write((int) x);
    return out.toByteArray();
  }

  static byte[] vint(int field, long value) {
    return concat(tag(field, 0), varint(value));
  }

  static byte[] len(int field, byte[] payload) {
    return concat(tag(field, 2), varint(payload.length), payload);
  }

  static byte[] str(int field, String value) {
    return len(field, value.getBytes(StandardCharsets.UTF_8));
  }

  static byte[] timestamp(Instant instant) {
    return concat(vint(1, instant.getEpochSecond()), vint(2, instant.getNano()));
  }

  static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.write(part, 0, part.length);
    }
    return out.toByteArray();
  }

  static byte[] gzip(byte[] raw) {
    try {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
        gz.write(raw);
      }
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * A small compressed blob that inflates to {@code length} zero bytes — the
   * "zip bomb" shape for decompression-ceiling tests. Streamed in chunks so
   * the test never holds the inflated payload.
   */
  public static byte[] gzipZeros(int length) {
    return gzipWithZeroPadding(new byte[0], length);
  }

  /**
   * gzip() of {@code head} followed by one length-delimited unknown field
   * (field 30) carrying {@code zeroTail} zero bytes. The tail is wire-valid
   * and parses cleanly, so a valid {@code head} still decodes end-to-end —
   * only the decoder's inflation ceiling can reject the payload.
   */
  public static byte[] gzipWithZeroPadding(byte[] head, int zeroTail) {
    byte[] paddingTag = concat(tag(30, 2), varint(zeroTail));
    try {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
        gz.write(head);
        gz.write(paddingTag);
        byte[] zeros = new byte[8192];
        int remaining = zeroTail;
        while (remaining > 0) {
          int n = Math.min(remaining, zeros.length);
          gz.write(zeros, 0, n);
          remaining -= n;
        }
      }
      return out.toByteArray();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
