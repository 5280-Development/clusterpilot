package io.github.fifty280.cluster.pilot.hosted;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Minimal OIDC provider for hosted-mode integration tests, backed by the JDK's
 * {@link HttpServer} (no extra test dependencies).
 *
 * <p>Serves:
 * <ul>
 *   <li>{@code /.well-known/openid-configuration} — discovery metadata
 *   <li>{@code /jwks} — the RSA public key used to verify issued tokens
 *   <li>{@code /authorize} — immediately redirects back with a fixed
 *       authorization code, echoing {@code state} and remembering {@code nonce}
 *   <li>{@code /token} — answers the code exchange with an {@code id_token}
 *       signed by the test key
 *   <li>{@code /userinfo}, {@code /logout} — trivial JSON/200 stubs
 * </ul>
 */
public final class MockOidcServer {

  public static final String CLIENT_ID = "clusterpilot-test";
  public static final String USER_SUB = "user-123";
  private static final String KEY_ID = "mock-oidc-key";

  private final HttpServer server;
  private final RSAPrivateKey privateKey;
  private final RSAPublicKey publicKey;
  private final AtomicReference<String> lastNonce = new AtomicReference<>();
  private final String issuer;

  private MockOidcServer(HttpServer server, KeyPair keyPair) {
    this.server = server;
    this.privateKey = (RSAPrivateKey) keyPair.getPrivate();
    this.publicKey = (RSAPublicKey) keyPair.getPublic();
    this.issuer = "http://127.0.0.1:" + server.getAddress().getPort();
  }

  public static MockOidcServer start() {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      KeyPair keyPair = generator.generateKeyPair();

      HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      MockOidcServer mock = new MockOidcServer(http, keyPair);
      http.createContext("/.well-known/openid-configuration", mock::discovery);
      http.createContext("/jwks", mock::jwks);
      http.createContext("/authorize", mock::authorize);
      http.createContext("/token", mock::token);
      http.createContext("/userinfo", MockOidcServer::userinfo);
      http.createContext("/logout", MockOidcServer::noContent);
      http.start();
      return mock;
    } catch (Exception e) {
      throw new IllegalStateException("failed to start mock OIDC server", e);
    }
  }

  public void shutdown() {
    server.stop(0);
  }

  public String issuer() {
    return issuer;
  }

  /** A valid RS256 bearer token for {@code sub} expiring in one hour. */
  public String bearerToken(String subject) {
    return bearerToken(subject, Map.of());
  }

  /**
   * A valid bearer token for {@code sub} carrying extra claims — used to give
   * a principal {@code roles}/{@code groups} memberships for registry-policy
   * and admin-role tests (REQ-014.5).
   */
  public String bearerToken(String subject, Map<String, Object> extraClaims) {
    JWTClaimsSet.Builder claims =
        new JWTClaimsSet.Builder()
            .issuer(issuer)
            .subject(subject)
            .audience(CLIENT_ID)
            .issueTime(Date.from(Instant.now()))
            .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
            .claim("email", "test@example.com");
    extraClaims.forEach(claims::claim);
    return sign(claims.build(), privateKey);
  }

  /** A token whose expiry is in the past — must be rejected. */
  public String expiredToken(String subject) {
    return sign(
        new JWTClaimsSet.Builder()
            .issuer(issuer)
            .subject(subject)
            .audience(CLIENT_ID)
            .issueTime(Date.from(Instant.now().minusSeconds(7200)))
            .expirationTime(Date.from(Instant.now().minusSeconds(3600)))
            .build(),
        privateKey);
  }

  /** A well-formed token signed by an unrelated key — must be rejected. */
  public String foreignSignedToken(String subject) {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      return sign(
          new JWTClaimsSet.Builder()
              .issuer(issuer)
              .subject(subject)
              .audience(CLIENT_ID)
              .issueTime(Date.from(Instant.now()))
              .expirationTime(Date.from(Instant.now().plusSeconds(3600)))
              .build(),
          (RSAPrivateKey) generator.generateKeyPair().getPrivate());
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private String sign(JWTClaimsSet claims, RSAPrivateKey signingKey) {
    try {
      SignedJWT jwt =
          new SignedJWT(
              new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(KEY_ID).build(), claims);
      jwt.sign(new RSASSASigner(signingKey));
      return jwt.serialize();
    } catch (Exception e) {
      throw new IllegalStateException("failed to sign test JWT", e);
    }
  }

  // ------------------------------------------------------------- endpoints

  private void discovery(HttpExchange exchange) throws IOException {
    json(
        exchange,
        """
        {
          "issuer": "%s",
          "authorization_endpoint": "%s/authorize",
          "token_endpoint": "%s/token",
          "userinfo_endpoint": "%s/userinfo",
          "end_session_endpoint": "%s/logout",
          "jwks_uri": "%s/jwks",
          "response_types_supported": ["code"],
          "grant_types_supported": ["authorization_code"],
          "subject_types_supported": ["public"],
          "id_token_signing_alg_values_supported": ["RS256"]
        }
        """
            .formatted(issuer, issuer, issuer, issuer, issuer, issuer));
  }

  private void jwks(HttpExchange exchange) throws IOException {
    RSAKey jwk =
        new RSAKey.Builder(publicKey)
            .keyID(KEY_ID)
            .algorithm(JWSAlgorithm.RS256)
            .build();
    json(exchange, new JWKSet(jwk).toString());
  }

  private void authorize(HttpExchange exchange) throws IOException {
    Map<String, String> params = query(exchange);
    String nonce = params.get("nonce");
    if (nonce != null) {
      lastNonce.set(nonce);
    }
    String location =
        params.get("redirect_uri") + "?code=mock-auth-code&state=" + params.get("state");
    exchange.getResponseHeaders().set("Location", location);
    exchange.sendResponseHeaders(302, -1);
    exchange.close();
  }

  private void token(HttpExchange exchange) throws IOException {
    // The authorization-code exchange: answer with a signed ID token carrying
    // the nonce the client asked for (echoed at /authorize).
    Instant now = Instant.now();
    String idToken =
        sign(
            new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(USER_SUB)
                .audience(CLIENT_ID)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(3600)))
                .claim("nonce", lastNonce.get())
                .claim("name", "Test User")
                .claim("email", "test@example.com")
                .build(),
            privateKey);
    json(
        exchange,
        """
        {
          "access_token": "%s",
          "token_type": "Bearer",
          "expires_in": 3600,
          "id_token": "%s"
        }
        """
            .formatted(bearerToken(USER_SUB), idToken));
  }

  private static void userinfo(HttpExchange exchange) throws IOException {
    json(
        exchange,
        """
        {"sub": "%s", "name": "Test User", "email": "test@example.com"}
        """
            .formatted(USER_SUB));
  }

  private static void noContent(HttpExchange exchange) throws IOException {
    exchange.sendResponseHeaders(200, -1);
    exchange.close();
  }

  // ---------------------------------------------------------------- helpers

  private static void json(HttpExchange exchange, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    exchange.getResponseBody().write(bytes);
    exchange.close();
  }

  private static Map<String, String> query(HttpExchange exchange) {
    Map<String, String> params = new LinkedHashMap<>();
    String raw = exchange.getRequestURI().getRawQuery();
    if (raw == null) {
      return params;
    }
    for (String pair : raw.split("&")) {
      int eq = pair.indexOf('=');
      if (eq > 0) {
        params.put(
            decode(pair.substring(0, eq)),
            decode(pair.substring(eq + 1)));
      }
    }
    return params;
  }

  private static String decode(String value) {
    return URLDecoder.decode(value, StandardCharsets.UTF_8);
  }
}
