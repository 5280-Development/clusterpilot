package com.kubeview.hosted.vault;

import java.nio.file.Path;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.util.StringUtils;

/**
 * Hosted-mode vault wiring. Resolves the AES key from
 * {@code kubeview.hosted.vault.key} (environment, Base64) or, failing that,
 * {@code kubeview.hosted.vault.keystore.*}. No configured key source → startup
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
        "hosted mode requires a vault key: set kubeview.hosted.vault.key"
            + " (KUBEVIEW_VAULT_KEY, base64 AES key) or"
            + " kubeview.hosted.vault.keystore.path");
  }
}
