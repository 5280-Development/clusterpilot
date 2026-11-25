package io.github.fifty280.cluster.pilot.hosted.vault;

import java.nio.file.Path;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.util.StringUtils;

/**
 * Hosted-mode vault wiring. Resolves the AES key from
 * {@code clusterpilot.hosted.vault.key} (environment, Base64) or, failing that,
 * {@code clusterpilot.hosted.vault.keystore.*}. No configured key source → startup
 * fails: hosting credentials under no key is worse than not starting.
 */
@Configuration
@Profile("hosted")
@EnableConfigurationProperties(VaultProperties.class)
public class VaultConfig {

  @Bean
  CredentialVault credentialVault(VaultProperties properties) {
    if (StringUtils.hasText(properties.key())) {
      return CredentialVault.fromEncodedKey(properties.key());
    }
    VaultProperties.Keystore keystore = properties.keystore();
    if (keystore != null && StringUtils.hasText(keystore.path())) {
      return CredentialVault.fromKeystore(
          Path.of(keystore.path()),
          keystore.type(),
          keystore.password() == null ? "" : keystore.password(),
          keystore.keyAlias(),
          keystore.keyPassword() == null ? "" : keystore.keyPassword());
    }
    throw new IllegalStateException(
        "hosted mode requires a vault key: set clusterpilot.hosted.vault.key"
            + " (CLUSTERPILOT_VAULT_KEY, base64 AES key) or"
            + " clusterpilot.hosted.vault.keystore.path");
  }
}
