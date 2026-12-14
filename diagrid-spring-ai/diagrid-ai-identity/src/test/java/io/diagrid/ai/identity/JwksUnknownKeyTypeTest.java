package io.diagrid.ai.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.JWTClaimsSet;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * A key set holding a key type the verifier does not know, served by a real JWKS endpoint.
 *
 * <p>Issuers are expected to publish post-quantum ML-DSA keys ({@code kty: AKP}) next to their RSA
 * and EC keys. A JWKS library that rejects the set at the first unknown key would fail every token,
 * RS256 ones included. nimbus-jose-jwt skips such keys today; this pins that, so an upgrade that
 * changes it fails here rather than at a customer. The set is served over HTTP so nimbus's own
 * parsing runs: the in-memory key source other tests use skips it.
 */
class JwksUnknownKeyTypeTest {

  private static final String JWKS_PATH = "/jwks.json";

  /** An ML-DSA-44 public key is 1312 bytes (FIPS 204). */
  private static final int ML_DSA_44_PUBLIC_KEY_BYTES = 1312;

  private HttpServer server;
  private String jwksUri;
  private String publishedKeys;

  @BeforeEach
  void startJwksEndpoint() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(JWKS_PATH, exchange -> {
      byte[] body = publishedKeys.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, body.length);
      try (OutputStream out = exchange.getResponseBody()) {
        out.write(body);
      }
    });
    server.start();
    jwksUri = "http://127.0.0.1:" + server.getAddress().getPort() + JWKS_PATH;
  }

  @AfterEach
  void stopJwksEndpoint() {
    server.stop(0);
  }

  @Test
  @DisplayName("an RS256 token verifies when the key set also holds an ML-DSA (AKP) key")
  void rs256TokenVerifiesBesideAnAkpKey() throws ParseException {
    TestTokens rsa = TestTokens.generate();
    List<Object> keys = new ArrayList<>();
    // The unknown key comes first, so a library that stops at it never reaches the RSA key.
    keys.add(mlDsaJwk());
    keys.addAll(JSONObjectUtils.getJSONArray(JSONObjectUtils.parse(rsa.publicJwkSetJson()), "keys"));
    publishedKeys = JSONObjectUtils.toJSONString(Map.of("keys", keys));
    JwksVerifier verifier = new JwksVerifier(TestTokens.ISSUER, "", jwksUri);

    String token = rsa.signRs256(new JWTClaimsSet.Builder()
        .subject("alice@example.com")
        .issuer(TestTokens.ISSUER)
        .expirationTime(new Date(System.currentTimeMillis() + 3_600_000L))
        .build());

    assertEquals("alice@example.com", verifier.verify(token).get("sub"));
  }

  /** An ML-DSA-44 public key. The bytes are arbitrary: nothing may try to use this key. */
  private static Map<String, Object> mlDsaJwk() {
    byte[] pub = new byte[ML_DSA_44_PUBLIC_KEY_BYTES];
    new SecureRandom().nextBytes(pub);
    return Map.of(
        "kty", "AKP",
        "alg", "ML-DSA-44",
        "kid", "ml-dsa",
        "use", "sig",
        "pub", Base64.getUrlEncoder().withoutPadding().encodeToString(pub));
  }
}
