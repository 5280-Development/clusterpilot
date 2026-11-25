package io.github.fifty280.cluster.pilot.config;

import static org.springframework.security.config.Customizer.withDefaults;

import io.github.fifty280.cluster.pilot.hosted.HostedModeProperties;
import java.util.List;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.oidc.OidcScopes;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestHeaderRequestMatcher;
import org.springframework.util.StringUtils;

/**
 * REQ-001.3 / REQ-014.1 — hosted mode security: everything requires an
 * authenticated principal. Two ways to establish one:
 *
 * <ul>
 *   <li>OIDC authorization-code login ({@code oauth2Login}) — establishes a
 *       server-side session; browsers and the WS handshake authenticate with
 *       the session cookie.
 *   <li>OAuth2 resource server ({@code Bearer} JWT) — for non-browser clients.
 * </ul>
 *
 * <p>Fail-closed behavior:
 * <ul>
 *   <li>Missing/invalid {@code clusterpilot.hosted.*} config fails boot (validated
 *       {@link HostedModeProperties} + eager OIDC discovery in both beans below).
 *   <li>Unauthenticated {@code /api/**} and {@code /ws} get 401 — never a
 *       redirect that could surface app content or a misleading 200; other
 *       unauthenticated paths go through the normal login redirect.
 * </ul>
 *
 * <p>CSRF uses the SPA-standard cookie repository ({@code XSRF-TOKEN} readable
 * by Angular); requests carrying an {@code Authorization} header are exempt —
 * bearer tokens are not ambient credentials and are not CSRF-able.
 */
@Configuration
@Profile("hosted")
@EnableConfigurationProperties(HostedModeProperties.class)
public class HostedSecurityConfig {

  @Bean
  SecurityFilterChain hostedSecurityFilterChain(HttpSecurity http) throws Exception {
    return http.csrf(
            csrf ->
                csrf.csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                    .ignoringRequestMatchers(
                        new RequestHeaderRequestMatcher("Authorization")))
        .authorizeHttpRequests(
            auth ->
                auth.requestMatchers("/oauth2/**", "/login/**", "/error")
                    .permitAll()
                    .anyRequest()
                    .authenticated())
        .oauth2Login(withDefaults())
        .oauth2ResourceServer(resourceServer -> resourceServer.jwt(withDefaults()))
        .exceptionHandling(
            exceptions ->
                exceptions.defaultAuthenticationEntryPointFor(
                    new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                    new OrRequestMatcher(
                        PathPatternRequestMatcher.withDefaults().matcher("/api/**"),
                        PathPatternRequestMatcher.withDefaults().matcher("/ws"))))
        .build();
  }

  /**
   * Single-client OIDC registration. {@code fromIssuerLocation} performs
   * discovery eagerly — an unreachable or non-OIDC issuer fails startup.
   */
  @Bean
  ClientRegistrationRepository clusterpilotClientRegistrationRepository(
      HostedModeProperties properties) {
    ClientRegistration registration =
        ClientRegistrations.fromIssuerLocation(properties.issuerUri())
            .registrationId("clusterpilot")
            .clientId(properties.clientId())
            .clientSecret(properties.clientSecret())
            .scope(OidcScopes.OPENID, OidcScopes.PROFILE, OidcScopes.EMAIL)
            .build();
    return new InMemoryClientRegistrationRepository(registration);
  }

  /**
   * JWT decoder for bearer tokens, built from issuer discovery (also eager —
   * fail-fast). Optionally enforces an audience claim when
   * {@code clusterpilot.hosted.audience} is configured.
   */
  @Bean
  JwtDecoder hostedJwtDecoder(HostedModeProperties properties) {
    NimbusJwtDecoder decoder = JwtDecoders.fromIssuerLocation(properties.issuerUri());
    if (StringUtils.hasText(properties.audience())) {
      OAuth2TokenValidator<Jwt> validator =
          new DelegatingOAuth2TokenValidator<>(
              JwtValidators.createDefaultWithIssuer(properties.issuerUri()),
              new JwtClaimValidator<List<String>>(
                  JwtClaimNames.AUD,
                  audiences -> audiences.contains(properties.audience())));
      decoder.setJwtValidator(validator);
    }
    return decoder;
  }
}
