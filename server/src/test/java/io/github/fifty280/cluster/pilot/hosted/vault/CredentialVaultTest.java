package io.github.fifty280.cluster.pilot.hosted.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * REQ-014.3 — the credential vault keeps kubeconfigs AES-GCM-encrypted:
 * ciphertext is what reaches storage, every record carries its own nonce, a
 * round-trip restores the exact plaintext, and any tampering fails the GCM
 * authentication tag — never a partial/garbled decrypt.
 */
class CredentialVaultTest {

  private static final byte[] KEY = keyBytes(1);
  private static final String PLAINTEXT =
      """
      apiVersion: v1
      kind: Config
      clusters:
      - name: prod
        cluster:
          server: https://prod.example.com:6443
          certificate-authority-data: cHJvZC1jYQ==
      users:
      - name: admin
        user:
          token: super-secret-token-abc123
      contexts:
      - name: prod
        context:
          cluster: prod
          user: admin
      current-context: prod
      """;

  private static byte[] keyBytes(int seed) {
    byte[] bytes = new byte[32];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) (seed * 31 + i);
    }
    return bytes;
  }

  @Test
  void ciphertext_differs_from_plaintext_and_roundtrips() {
    CredentialVault vault = new CredentialVault(KEY);
    byte[] plaintext = PLAINTEXT.getBytes(StandardCharsets.UTF_8);

    CredentialVault.Encrypted sealed = vault.encrypt(plaintext);

    assertThat(sealed.ciphertext()).isNotEqualTo(plaintext);
    assertThat(new String(sealed.ciphertext(), StandardCharsets.ISO_8859_1))
        .as("no plaintext fragment may survive in the ciphertext")
        .doesNotContain("super-secret-token-abc123")
        .doesNotContain("prod.example.com");
    assertThat(sealed.nonce()).hasSize(12);

    byte[] restored = vault.decrypt(sealed.nonce(), sealed.ciphertext());
    assertThat(restored).isEqualTo(plaintext);
  }

  @Test
  void same_plaintext_produces_different_nonce_and_ciphertext_per_record() {
    CredentialVault vault = new CredentialVault(KEY);
    byte[] plaintext = PLAINTEXT.getBytes(StandardCharsets.UTF_8);

    CredentialVault.Encrypted first = vault.encrypt(plaintext);
    CredentialVault.Encrypted second = vault.encrypt(plaintext);

    assertThat(first.nonce())
        .as("per-record nonce: identical plaintext must get a fresh nonce")
        .isNotEqualTo(second.nonce());
    assertThat(first.ciphertext()).isNotEqualTo(second.ciphertext());
    // Both still round-trip.
    assertThat(vault.decrypt(second.nonce(), second.ciphertext())).isEqualTo(plaintext);
  }

  @Test
  void tampered_ciphertext_fails_authentication_with_no_plaintext() {
    CredentialVault vault = new CredentialVault(KEY);
    CredentialVault.Encrypted sealed =
        vault.encrypt(PLAINTEXT.getBytes(StandardCharsets.UTF_8));

    byte[] tampered = sealed.ciphertext().clone();
    tampered[5] ^= 0x01;

    assertThatThrownBy(() -> vault.decrypt(sealed.nonce(), tampered))
        .as("flipped ciphertext bit must fail the GCM tag, never decrypt partially")
        .isInstanceOf(CredentialVault.VaultAuthenticationException.class);
  }

  @Test
  void tampered_tag_fails_authentication() {
    CredentialVault vault = new CredentialVault(KEY);
    CredentialVault.Encrypted sealed =
        vault.encrypt(PLAINTEXT.getBytes(StandardCharsets.UTF_8));

    // The GCM tag is the last 16 bytes of AES/GCM/NoPadding output.
    byte[] tamperedTag = sealed.ciphertext().clone();
    tamperedTag[tamperedTag.length - 1] ^= 0x01;

    assertThatThrownBy(() -> vault.decrypt(sealed.nonce(), tamperedTag))
        .isInstanceOf(CredentialVault.VaultAuthenticationException.class);
  }

  @Test
  void tampered_nonce_fails_authentication() {
    CredentialVault vault = new CredentialVault(KEY);
    CredentialVault.Encrypted sealed =
        vault.encrypt(PLAINTEXT.getBytes(StandardCharsets.UTF_8));

    byte[] wrongNonce = sealed.nonce().clone();
    wrongNonce[0] ^= 0x01;

    assertThatThrownBy(() -> vault.decrypt(wrongNonce, sealed.ciphertext()))
        .isInstanceOf(CredentialVault.VaultAuthenticationException.class);
  }

  @Test
  void wrong_key_fails_authentication() {
    CredentialVault writer = new CredentialVault(KEY);
    CredentialVault reader = new CredentialVault(keyBytes(9));

    CredentialVault.Encrypted sealed =
        writer.encrypt(PLAINTEXT.getBytes(StandardCharsets.UTF_8));

    assertThatThrownBy(() -> reader.decrypt(sealed.nonce(), sealed.ciphertext()))
        .isInstanceOf(CredentialVault.VaultAuthenticationException.class);
  }

  @Test
  void rejects_invalid_key_material() {
    assertThatThrownBy(() -> new CredentialVault(new byte[] {1, 2, 3, 4, 5}))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("AES");
  }

  @Test
  void resolves_key_from_base64_environment_value() {
    String base64 = Base64.getEncoder().encodeToString(KEY);

    CredentialVault vault = CredentialVault.fromEncodedKey(base64);

    CredentialVault.Encrypted sealed =
        vault.encrypt(PLAINTEXT.getBytes(StandardCharsets.UTF_8));
    assertThat(new CredentialVault(KEY).decrypt(sealed.nonce(), sealed.ciphertext()))
        .isEqualTo(PLAINTEXT.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void resolves_key_from_keystore(@TempDir java.nio.file.Path tempDir) throws Exception {
    // A JCEKS keystore holding an AES secret key — the env/keystore key-source
    // alternative required by REQ-014.3.
    KeyGenerator generator = KeyGenerator.getInstance("AES");
    generator.init(256);
    SecretKey stored = generator.generateKey();

    java.nio.file.Path keystorePath = tempDir.resolve("vault.jceks");
    KeyStore keyStore = KeyStore.getInstance("JCEKS");
    keyStore.load(null, null);
    keyStore.setEntry(
        "clusterpilot-vault",
        new KeyStore.SecretKeyEntry(stored),
        new KeyStore.PasswordProtection("entry-pass".toCharArray()));
    try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(keystorePath)) {
      keyStore.store(out, "store-pass".toCharArray());
    }

    CredentialVault vault =
        CredentialVault.fromKeystore(
            keystorePath, "JCEKS", "store-pass", "clusterpilot-vault", "entry-pass");

    byte[] plaintext = PLAINTEXT.getBytes(StandardCharsets.UTF_8);
    CredentialVault.Encrypted sealed = vault.encrypt(plaintext);
    assertThat(vault.decrypt(sealed.nonce(), sealed.ciphertext())).isEqualTo(plaintext);
    // And it really is the keystore's key, not a generated one.
    assertThat(Arrays.equals(vault.keyBytes(), stored.getEncoded())).isTrue();
  }
}
