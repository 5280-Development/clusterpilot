package io.github.fifty280.cluster.pilot.hosted.vault;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * REQ-014.3 — AES-256-GCM credential vault. Uploaded kubeconfig bytes are
 * sealed with a fresh random 96-bit nonce per record; only ciphertext + nonce
 * ever reach storage. {@link #decrypt} either returns the exact original
 * plaintext or throws {@link VaultAuthenticationException} — GCM's
 * authentication tag means tampered ciphertext, nonce, or key never yields a
 * partial decrypt.
 *
 * <p>Key material arrives via {@link #fromEncodedKey(String) environment
 * (base64)} or {@link #fromKeystore keystore} — see {@code VaultConfig} for how
 * {@code clusterpilot.hosted.vault.*} properties resolve the key at boot
 * (fail-closed when neither is configured).
 */
public final class CredentialVault {

  /** GCM nonce length — 96 bits is the recommended size for random nonces. */
  public static final int NONCE_LENGTH = 12;

  private static final int TAG_BITS = 128;
  private static final String TRANSFORMATION = "AES/GCM/NoPadding";

  private final SecretKey key;
  private final SecureRandom random = new SecureRandom();

  /**
   * Vault over raw AES key bytes (must be 16/24/32 bytes — AES-128/192/256).
   * The caller's array is copied.
   */
  public CredentialVault(byte[] keyBytes) {
    if (keyBytes == null
        || (keyBytes.length != 16 && keyBytes.length != 24 && keyBytes.length != 32)) {
      throw new IllegalArgumentException(
          "AES key must be 16, 24, or 32 bytes, got "
              + (keyBytes == null ? "null" : keyBytes.length));
    }
    this.key = new SecretKeySpec(Arrays.copyOf(keyBytes, keyBytes.length), "AES");
  }

  public CredentialVault(SecretKey key) {
    if (key == null || !"AES".equalsIgnoreCase(key.getAlgorithm())) {
      throw new IllegalArgumentException("vault requires an AES key");
    }
    this.key = key;
  }

  /**
   * Builds a vault from a Base64-encoded key — the value carried by
   * {@code clusterpilot.hosted.vault.key} / {@code CLUSTERPILOT_VAULT_KEY}.
   */
  public static CredentialVault fromEncodedKey(String base64Key) {
    byte[] keyBytes;
    try {
      keyBytes = Base64.getDecoder().decode(base64Key);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("vault key is not valid Base64", e);
    }
    return new CredentialVault(keyBytes);
  }

  /**
   * Builds a vault from an AES {@link KeyStore.SecretKeyEntry} in a JCEKS /
   * PKCS12 keystore — the keystore alternative for key delivery.
   */
  public static CredentialVault fromKeystore(
      Path keystorePath, String type, String storePassword, String keyAlias, String keyPassword) {
    try {
      KeyStore keyStore = KeyStore.getInstance(type);
      try (InputStream in = Files.newInputStream(keystorePath)) {
        keyStore.load(in, storePassword.toCharArray());
      }
      KeyStore.Entry entry =
          keyStore.getEntry(
              keyAlias, new KeyStore.PasswordProtection(keyPassword.toCharArray()));
      if (!(entry instanceof KeyStore.SecretKeyEntry secretEntry)) {
        throw new IllegalArgumentException(
            "keystore " + keystorePath + " has no secret-key entry named " + keyAlias);
      }
      return new CredentialVault(secretEntry.getSecretKey());
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("unable to load vault key from " + keystorePath, e);
    }
  }

  /** Copy of the key bytes — for tests verifying keystore/env resolution. */
  public byte[] keyBytes() {
    return key.getEncoded() == null ? null : Arrays.copyOf(key.getEncoded(), key.getEncoded().length);
  }

  /** Sealed record: the random nonce plus the ciphertext-and-tag bytes. */
  public record Encrypted(byte[] nonce, byte[] ciphertext) {}

  /**
   * Encrypts {@code plaintext} under a freshly generated random nonce.
   * Identical plaintext sealed twice yields different nonce + ciphertext
   * (per-record nonce).
   */
  public Encrypted encrypt(byte[] plaintext) {
    try {
      byte[] nonce = new byte[NONCE_LENGTH];
      random.nextBytes(nonce);
      Cipher cipher = Cipher.getInstance(TRANSFORMATION);
      cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
      return new Encrypted(nonce, cipher.doFinal(plaintext));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("vault encryption failed", e);
    }
  }

  /**
   * Decrypts a sealed record. Any tampering with the ciphertext, tag, or
   * nonce — or the wrong key — fails the GCM authentication tag: a
   * {@link VaultAuthenticationException} is thrown and no plaintext is
   * produced.
   */
  public byte[] decrypt(byte[] nonce, byte[] ciphertext) {
    try {
      Cipher cipher = Cipher.getInstance(TRANSFORMATION);
      cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
      return cipher.doFinal(ciphertext);
    } catch (GeneralSecurityException e) {
      throw new VaultAuthenticationException(
          "vault record failed GCM integrity check", e);
    }
  }

  /**
   * The sealed record failed integrity/authenticity verification. Never
   * carries plaintext.
   */
  public static final class VaultAuthenticationException extends RuntimeException {
    public VaultAuthenticationException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
