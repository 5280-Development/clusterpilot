package io.github.fifty280.cluster.pilot.hosted.vault;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Vault key-source configuration. Exactly one source must be configured:
 *
 * <ul>
 *   <li>{@code clusterpilot.hosted.vault.key} — Base64-encoded AES key (16/24/32
 *       bytes decoded), supplied via {@code CLUSTERPILOT_VAULT_KEY}.
 *   <li>{@code clusterpilot.hosted.vault.keystore.*} — a JCEKS/PKCS12 keystore
 *       holding the AES key as a secret-key entry.
 * </ul>
 *
 * <p>Resolution is fail-closed in {@code VaultConfig}: a hosted process with
 * neither source refuses to start rather than storing credentials under an
 * improvised key.
 */
@ConfigurationProperties(prefix = "clusterpilot.hosted.vault")
public record VaultProperties(

    /** Base64-encoded AES key. */
    String key,

    /** Optional keystore key-source. */
    Keystore keystore) {

  public record Keystore(
      /** Keystore file path. */
      String path,
      /** Keystore type — {@code JCEKS} or {@code PKCS12} (default JCEKS). */
      String type,
      /** Keystore password. */
      String password,
      /** Alias of the secret-key entry (default {@code clusterpilot-vault}). */
      String keyAlias,
      /** Entry password. */
      String keyPassword) {

    public Keystore {
      if (type == null || type.isBlank()) {
        type = "JCEKS";
      }
      if (keyAlias == null || keyAlias.isBlank()) {
        keyAlias = "clusterpilot-vault";
      }
    }
  }
}
