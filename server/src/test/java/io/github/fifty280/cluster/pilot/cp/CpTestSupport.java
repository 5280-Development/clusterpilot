package io.github.fifty280.cluster.pilot.cp;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Test-side tar archive writer — emits a single-file ustar archive (512-byte
 * header, padded data, two end-of-archive blocks) so tests can round-trip
 * real tar bytes through the cp endpoints without commons-compress.
 */
public final class CpTestSupport {

  private CpTestSupport() {}

  /** A tar archive containing one regular file {@code name} with {@code data}. */
  public static byte[] tarOf(String name, byte[] data) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] header = new byte[512];
    writeField(header, 0, 100, name);
    writeField(header, 100, 8, "0000644\0"); // mode
    writeField(header, 108, 8, "0000000\0"); // uid
    writeField(header, 116, 8, "0000000\0"); // gid
    writeField(header, 124, 12, String.format(Locale.ROOT, "%011o\0", data.length));
    writeField(header, 136, 12, "00000000000\0"); // mtime
    for (int i = 148; i < 156; i++) {
      header[i] = ' '; // checksum field counts as spaces while computing
    }
    header[156] = '0'; // typeflag: regular file
    writeField(header, 257, 6, "ustar\0");
    writeField(header, 263, 2, "00");
    writeField(header, 265, 32, "user");
    writeField(header, 297, 32, "group");
    long sum = 0;
    for (byte b : header) {
      sum += b & 0xff;
    }
    writeField(header, 148, 8, String.format(Locale.ROOT, "%06o\0 ", sum));
    out.write(header, 0, header.length);
    out.write(data, 0, data.length);
    int pad = (512 - (data.length % 512)) % 512;
    out.write(new byte[pad], 0, pad);
    out.write(new byte[1024], 0, 1024); // end-of-archive markers
    return out.toByteArray();
  }

  private static void writeField(byte[] block, int offset, int width, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    int n = Math.min(bytes.length, width);
    System.arraycopy(bytes, 0, block, offset, n);
    for (int i = offset + n; i < offset + width; i++) {
      block[i] = 0;
    }
  }
}
