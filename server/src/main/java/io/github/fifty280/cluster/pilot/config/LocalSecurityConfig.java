package io.github.fifty280.cluster.pilot.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;

/**
 * REQ-001.2 — local mode: loopback-only listener (see application-local.yml,
 * {@code server.address: 127.0.0.1}) and no authentication. The loopback bind is
 * the security boundary; hosted mode installs its own chain (OIDC) instead.
 */
@Configuration
@Profile("local")
public class LocalSecurityConfig {

  @Bean
  SecurityFilterChain localSecurityFilterChain(HttpSecurity http) throws Exception {
    // CSRF protection is N/A in the local profile: the chain permits every
    // request and issues no cookie or session credential, so a forged
    // cross-site request carries no ambient authority to abuse. Hosted
    // mode (OIDC) uses a different filter chain.
    return http.csrf(AbstractHttpConfigurer::disable)
        .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
        .build();
  }
}
