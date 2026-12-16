package io.diagrid.ai.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Verification is fail-closed, so most of what matters here is what gets rejected and with which
 * code. The codes are a cross-SDK contract, so each case asserts the exact string, not merely that
 * something was thrown.
 */
class JwksVerifierTest {

  private static TestTokens tokens;

  @BeforeAll
  static void generateKeypair() {
    tokens = TestTokens.generate();
  }

  private static JwksVerifier verifier() {
    return new JwksVerifier(TestTokens.ISSUER, "", tokens.publicJwkSource());
  }

  private static JwksVerifier verifierWithAudience(String audience) {
    return new JwksVerifier(TestTokens.ISSUER, audience, tokens.publicJwkSource());
  }

  private static JWTClaimsSet.Builder validClaims() {
    return new JWTClaimsSet.Builder()
        .subject("alice@example.com")
        .issuer(TestTokens.ISSUER)
        .issueTime(secondsFromNow(0))
        .expirationTime(secondsFromNow(3600));
  }

  private static Date secondsFromNow(long seconds) {
    return new Date(System.currentTimeMillis() + seconds * 1000L);
  }

  private static String codeOf(TokenVerifier verifier, String token) {
    return assertThrows(TokenVerificationException.class, () -> verifier.verify(token)).code();
  }

  @Nested
  @DisplayName("accepts")
  class Accepts {

    @Test
    void validToken() {
      Map<String, Object> claims = verifier().verify(tokens.signRs256(validClaims().build()));

      assertEquals("alice@example.com", claims.get("sub"));
      assertEquals(TestTokens.ISSUER, claims.get("iss"));
    }

    @Test
    @DisplayName("a token typed at+jwt, which is how dp-Sentry types the real credential")
    void atJwtTypedToken() {
      // Regression: Nimbus's default type verifier accepts only `JWT` or an absent `typ`, so every
      // real Catalyst credential was rejected before key selection ran -- and reported as "no
      // published signing key matches the token" while its key matched perfectly.
      Map<String, Object> claims = verifier().verify(tokens.signRs256AtJwt(validClaims().build()));

      assertEquals("alice@example.com", claims.get("sub"));
    }

    @Test
    @DisplayName("a token expired inside the 120s clock-skew allowance")
    void tokenExpiredWithinClockSkew() {
      String token = tokens.signRs256(validClaims().expirationTime(secondsFromNow(-60)).build());

      assertEquals("alice@example.com", verifier().verify(token).get("sub"));
    }

    @Test
    @DisplayName("any audience when none is configured, matching the reference SDK")
    void anyAudienceWhenNoneConfigured() {
      String token = tokens.signRs256(validClaims().audience("some-other-service").build());

      assertEquals("alice@example.com", verifier().verify(token).get("sub"));
    }

    @Test
    void matchingAudienceAmongSeveral() {
      String token = tokens.signRs256(validClaims().audience(List.of("other", "agents")).build());

      assertEquals("alice@example.com", verifierWithAudience("agents").verify(token).get("sub"));
    }

    @Test
    @DisplayName("any issuer when none is configured")
    void anyIssuerWhenNoneConfigured() {
      TokenVerifier anyIssuer = new JwksVerifier("", "", tokens.publicJwkSource());
      String token = tokens.signRs256(validClaims().issuer("https://somewhere-else.example").build());

      assertEquals("alice@example.com", anyIssuer.verify(token).get("sub"));
    }

    @Test
    void exposesTheFullPayloadForRicherPolicies() {
      String token = tokens.signRs256(validClaims().claim("tid", "acme-corp").claim("scp", List.of("a")).build());

      Map<String, Object> claims = verifier().verify(token);

      assertEquals("acme-corp", claims.get("tid"));
      assertEquals(List.of("a"), claims.get("scp"));
    }
  }

  @Nested
  @DisplayName("rejects")
  class Rejects {

    @Test
    void expiredToken() {
      String token = tokens.signRs256(validClaims().expirationTime(secondsFromNow(-3600)).build());

      assertEquals(OAuthErrorCodes.EXPIRED, codeOf(verifier(), token));
    }

    @Test
    void wrongIssuer() {
      String token = tokens.signRs256(validClaims().issuer("https://wrong-issuer.example").build());

      assertEquals(OAuthErrorCodes.INVALID_ISSUER, codeOf(verifier(), token));
    }

    @Test
    void wrongAudience() {
      String token = tokens.signRs256(validClaims().audience("not-us").build());

      assertEquals(OAuthErrorCodes.INVALID_AUDIENCE, codeOf(verifierWithAudience("agents"), token));
    }

    @Test
    @DisplayName("a missing audience when one is configured")
    void missingAudienceWhenConfigured() {
      String token = tokens.signRs256(validClaims().build());

      assertEquals(OAuthErrorCodes.INVALID_AUDIENCE, codeOf(verifierWithAudience("agents"), token));
    }

    @Test
    @DisplayName("a signature made with a key the issuer never published")
    void badSignature() {
      String token = TestTokens.signWithWrongKey(validClaims().build());

      assertEquals(OAuthErrorCodes.INVALID_SIGNATURE, codeOf(verifier(), token));
    }

    @Test
    void garbageToken() {
      assertEquals(OAuthErrorCodes.DECODE_ERROR, codeOf(verifier(), "not-a-jwt"));
    }

    @Test
    void emptyToken() {
      assertEquals(OAuthErrorCodes.DECODE_ERROR, codeOf(verifier(), ""));
    }

    @Test
    @DisplayName("an HS256 token, so a leaked public key cannot be used as an HMAC secret")
    void hs256Token() {
      String token = TestTokens.signHs256(validClaims().build());

      assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(verifier(), token));
    }

    @Test
    @DisplayName("an unsecured alg:none token, as a disallowed algorithm rather than as garbage")
    void unsecuredToken() {
      String token = TestTokens.unsecured(validClaims().build());

      // invalid_token, not decode_error: decode_error is reserved for a token that cannot be
      // parsed at all, which an alg:none JWT perfectly well can be.
      assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(verifier(), token));
    }

    @Test
    @DisplayName("a token whose header names no algorithm at all")
    void tokenWithoutAnAlgorithmHeader() {
      String token = TestTokens.withRawHeader("{\"typ\":\"JWT\"}", validClaims().build());

      assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(verifier(), token));
    }

    @Test
    @DisplayName("a token whose header is not JSON at all is a decode error")
    void tokenWithAnUnparseableHeader() {
      assertEquals(OAuthErrorCodes.DECODE_ERROR, codeOf(verifier(), "bm90LWpzb24.e30.c2ln"));
    }

    @Test
    void tokenWithoutSubject() {
      String token = tokens.signRs256(validClaims().subject(null).build());

      assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(verifier(), token));
    }

    @Test
    void tokenWithoutExpiry() {
      String token = tokens.signRs256(validClaims().expirationTime(null).build());

      assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(verifier(), token));
    }

    @Test
    void tokenWithoutIssuer() {
      TokenVerifier anyIssuer = new JwksVerifier("", "", tokens.publicJwkSource());
      String token = tokens.signRs256(validClaims().issuer(null).build());

      assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(anyIssuer, token));
    }

    @Test
    void tokenThatIsNotYetValid() {
      String token = tokens.signRs256(validClaims().notBeforeTime(secondsFromNow(3600)).build());

      assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(verifier(), token));
    }

    @Test
    @DisplayName("a not-before inside the clock-skew allowance is accepted")
    void notBeforeWithinClockSkew() {
      String token = tokens.signRs256(validClaims().notBeforeTime(secondsFromNow(60)).build());

      assertEquals("alice@example.com", verifier().verify(token).get("sub"));
    }
  }

  /**
   * A token with two defects at once must report the same code in every SDK, so the order the checks
   * run in is part of the contract rather than an implementation detail. The order is: required
   * claims, then lifetime, then issuer, then audience.
   */
  @Nested
  @DisplayName("checks claims in one fixed order, so a doubly-defective token has one answer")
  class ClaimCheckOrder {

    @Test
    @DisplayName("wrong issuer and wrong audience answers invalid_issuer")
    void issuerBeforeAudience() {
      String token = tokens.signRs256(validClaims()
          .issuer("https://wrong-issuer.example")
          .audience("not-us")
          .build());

      assertEquals(OAuthErrorCodes.INVALID_ISSUER, codeOf(verifierWithAudience("agents"), token));
    }

    @Test
    @DisplayName("expired and wrong issuer answers expired")
    void lifetimeBeforeIssuer() {
      String token = tokens.signRs256(validClaims()
          .issuer("https://wrong-issuer.example")
          .expirationTime(secondsFromNow(-3600))
          .build());

      assertEquals(OAuthErrorCodes.EXPIRED, codeOf(verifier(), token));
    }

    @Test
    @DisplayName("a missing required claim outranks an expired lifetime")
    void requiredClaimsBeforeLifetime() {
      String token = tokens.signRs256(
          validClaims().subject(null).expirationTime(secondsFromNow(-3600)).build());

      assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(verifier(), token));
    }
  }

  @Nested
  @DisplayName("answers 'not ready' rather than 'invalid' when")
  class NotReady {

    @Test
    @DisplayName("no published key matches the token's kid")
    void unknownKeyId() {
      String token = tokens.signRs256(validClaims().build(), TestTokens.OTHER_KEY_ID);

      assertThrows(VerifierNotReadyException.class, () -> verifier().verify(token));
    }

    @Test
    void theJwksEndpointIsUnreachable() {
      TokenVerifier unavailable =
          new JwksVerifier(TestTokens.ISSUER, "", TestTokens.unavailableJwkSource());
      String token = tokens.signRs256(validClaims().build());

      assertThrows(VerifierNotReadyException.class, () -> unavailable.verify(token));
    }

    @Test
    @DisplayName("warm-up against an unreachable endpoint does not throw")
    void warmSwallowsFailure() {
      new JwksVerifier(TestTokens.ISSUER, "", TestTokens.unavailableJwkSource()).warm();
    }
  }

  @Test
  @DisplayName("the returned claims cannot be mutated by the caller")
  void claimsAreUnmodifiable() {
    Map<String, Object> claims = verifier().verify(tokens.signRs256(validClaims().build()));

    assertThrows(UnsupportedOperationException.class, () -> claims.put("sub", "mallory@example.com"));
  }

  @Test
  @DisplayName("the algorithm allowlist is exactly the RSA and NIST-curve EC algorithms")
  void algorithmAllowlist() {
    assertEquals(
        Set.of("RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512"),
        JwksVerifier.ALLOWED_ALGORITHMS.stream().map(JWSAlgorithm::getName).collect(Collectors.toSet()));
  }

  @Test
  @DisplayName("the algorithm allowlist is built from the key-type table alone")
  void algorithmAllowlistIsTheKeyTypeTableUnion() {
    Set<JWSAlgorithm> union = JwksVerifier.ALGORITHMS_BY_KEY_TYPE.values().stream()
        .flatMap(entry -> entry.all().stream())
        .collect(Collectors.toSet());

    assertEquals(union, JwksVerifier.ALLOWED_ALGORITHMS);
  }

  @Test
  @DisplayName("a key never fits an algorithm outside its key type's full set")
  void keyAlgorithmsStayWithinTheirKeyTypeSet() {
    for (JWK key : List.of(rsaKey, p256Key, p384Key, p521Key)) {
      Set<JWSAlgorithm> all = JwksVerifier.ALGORITHMS_BY_KEY_TYPE.get(key.getKeyType()).all();
      assertTrue(all.containsAll(JwksVerifier.algorithmsFor(key)), key.getKeyID());
    }
  }

  /** Keys published without an {@code alg}, so only their type and curve decide what they verify. */
  private static RSAKey rsaKey;
  private static ECKey p256Key;
  private static ECKey p384Key;
  private static ECKey p521Key;

  @BeforeAll
  static void generateAlgorithmTableKeys() throws JOSEException {
    rsaKey = new RSAKeyGenerator(2048).keyID("rsa").generate();
    p256Key = new ECKeyGenerator(Curve.P_256).keyID("p256").generate();
    p384Key = new ECKeyGenerator(Curve.P_384).keyID("p384").generate();
    p521Key = new ECKeyGenerator(Curve.P_521).keyID("p521").generate();
  }

  /**
   * One row of the algorithm table: the key published under {@code kid}, the key that actually
   * signs, the algorithm the header names, and whether the token must verify.
   */
  private record AlgorithmCase(String name, JWK published, JWK signer, JWSAlgorithm alg, boolean verifies) {
    @Override
    public String toString() {
      return name;
    }
  }

  static Stream<AlgorithmCase> algorithmTable() {
    // A signer re-labelled with the published key's kid, so the token names a key of a different shape.
    ECKey p256AsRsa = new ECKey.Builder(p256Key).keyID(rsaKey.getKeyID()).build();
    ECKey p256AsP384 = new ECKey.Builder(p256Key).keyID(p384Key.getKeyID()).build();
    return Stream.of(
        new AlgorithmCase("RS256 on an RSA key", rsaKey, rsaKey, JWSAlgorithm.RS256, true),
        new AlgorithmCase("RS384 on an RSA key", rsaKey, rsaKey, JWSAlgorithm.RS384, true),
        new AlgorithmCase("RS512 on an RSA key", rsaKey, rsaKey, JWSAlgorithm.RS512, true),
        new AlgorithmCase("PS256 on an RSA key", rsaKey, rsaKey, JWSAlgorithm.PS256, true),
        new AlgorithmCase("PS384 on an RSA key", rsaKey, rsaKey, JWSAlgorithm.PS384, true),
        new AlgorithmCase("PS512 on an RSA key", rsaKey, rsaKey, JWSAlgorithm.PS512, true),
        new AlgorithmCase("ES256 on a P-256 key", p256Key, p256Key, JWSAlgorithm.ES256, true),
        new AlgorithmCase("ES384 on a P-384 key", p384Key, p384Key, JWSAlgorithm.ES384, true),
        new AlgorithmCase("ES512 on a P-521 key", p521Key, p521Key, JWSAlgorithm.ES512, true),
        new AlgorithmCase("ES256 whose kid names an RSA key", rsaKey, p256AsRsa, JWSAlgorithm.ES256, false),
        new AlgorithmCase("ES256 whose kid names a P-384 key", p384Key, p256AsP384, JWSAlgorithm.ES256, false),
        new AlgorithmCase("RS256 whose kid names a P-256 key", p256Key, rsaRelabelled(p256Key), JWSAlgorithm.RS256,
            false));
  }

  private static RSAKey rsaRelabelled(JWK published) {
    return new RSAKey.Builder(rsaKey).keyID(published.getKeyID()).build();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("algorithmTable")
  @DisplayName("the algorithm must fit the type and curve of the key the kid names")
  void algorithmFollowsTheNamedKey(AlgorithmCase row) throws JOSEException {
    JwksVerifier verifier = new JwksVerifier(
        TestTokens.ISSUER, "", new ImmutableJWKSet<>(new JWKSet(row.published().toPublicJWK())));
    String token = sign(row.signer(), row.alg(), validClaims().build());

    if (row.verifies()) {
      assertEquals("alice@example.com", verifier.verify(token).get("sub"));
    } else {
      assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(verifier, token));
    }
  }

  static Stream<Arguments> rejectedAlgorithms() {
    JWTClaimsSet claims = validClaims().build();
    return Stream.of(
        Arguments.of("none", TestTokens.unsecured(claims)),
        Arguments.of("HS256", TestTokens.signHs256(claims)),
        Arguments.of("EdDSA", TestTokens.withRawHeader("{\"alg\":\"EdDSA\",\"kid\":\"rsa\"}", claims)),
        Arguments.of("an unknown alg", TestTokens.withRawHeader("{\"alg\":\"XY999\",\"kid\":\"rsa\"}", claims)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("rejectedAlgorithms")
  @DisplayName("algorithms no key type accepts are rejected before any key is consulted")
  void algorithmsNoKeyAccepts(String name, String token) {
    JwksVerifier verifier =
        new JwksVerifier(TestTokens.ISSUER, "", new ImmutableJWKSet<>(new JWKSet(rsaKey.toPublicJWK())));

    assertEquals(OAuthErrorCodes.INVALID_TOKEN, codeOf(verifier, token));
  }

  @Test
  @DisplayName("a key that publishes an alg verifies only that alg, even one its type would allow")
  void keyPublishedAlgIsBinding() throws JOSEException {
    RSAKey pinned = new RSAKey.Builder(rsaKey).algorithm(JWSAlgorithm.RS256).build();
    JwksVerifier verifier =
        new JwksVerifier(TestTokens.ISSUER, "", new ImmutableJWKSet<>(new JWKSet(pinned.toPublicJWK())));

    assertEquals("alice@example.com",
        verifier.verify(sign(pinned, JWSAlgorithm.RS256, validClaims().build())).get("sub"));
    assertEquals(OAuthErrorCodes.INVALID_TOKEN,
        codeOf(verifier, sign(pinned, JWSAlgorithm.PS256, validClaims().build())));
  }

  @Test
  @DisplayName("a key whose published alg does not fit its own type verifies nothing")
  void keyPublishingAnAlgItsTypeCannotUse() {
    ECKey mislabelled = new ECKey.Builder(p384Key).algorithm(JWSAlgorithm.ES256).build();

    assertEquals(Set.of(), JwksVerifier.algorithmsFor(mislabelled.toPublicJWK()));
  }

  private static String sign(JWK key, JWSAlgorithm alg, JWTClaimsSet claims) throws JOSEException {
    SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(alg).keyID(key.getKeyID()).build(), claims);
    jwt.sign(key instanceof ECKey ec ? new ECDSASigner(ec) : new RSASSASigner((RSAKey) key));
    return jwt.serialize();
  }

  @Test
  @DisplayName("the constants match the reference SDK")
  void constantsMatchTheReferenceSdk() {
    assertEquals(120, JwksVerifier.CLOCK_SKEW_SECONDS);
    assertEquals(300, JwksVerifier.JWKS_CACHE_LIFETIME_SECONDS);
  }
}
