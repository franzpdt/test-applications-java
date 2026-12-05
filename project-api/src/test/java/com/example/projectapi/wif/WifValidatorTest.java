package com.example.projectapi.wif;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static com.example.projectapi.wif.WifTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Every check of the validator, against a stand-in issuer with real EC P-384 and RSA 2048 keys. */
class WifValidatorTest {

    private final KeyPair ec = ecKeyPair();
    private final KeyPair rsa = rsaKeyPair();
    private final KeyPair attacker = ecKeyPair();

    private Issuer issuer;
    private MutableClock clock;
    private WifValidator validator;
    private Logger wifLogger;
    private ListAppender<ILoggingEvent> appender;
    private LogstashEncoder encoder;

    @BeforeEach
    void setUp() throws Exception {
        wifLogger = (Logger) LoggerFactory.getLogger("wif");
        wifLogger.setLevel(Level.INFO);
        appender = new ListAppender<>();
        appender.start();
        wifLogger.addAppender(appender);
        encoder = new LogstashEncoder();
        encoder.setContext(wifLogger.getLoggerContext());
        encoder.start();

        issuer = new Issuer();
        publish(Map.of("EC384_0", ec.getPublic(), "RSA_0", rsa.getPublic()));
        clock = new MutableClock(NOW);
        validator = validator(config(c -> { }));
    }

    @AfterEach
    void tearDown() {
        wifLogger.detachAppender(appender);
        issuer.close();
    }

    private void publish(Map<String, PublicKey> keys) {
        issuer.jwks = jwks(new LinkedHashMap<>(keys));
    }

    private WifValidatorConfig config(Consumer<Map<String, String>> customise) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("WIF_ISSUER", issuer.url);
        env.put("WIF_AUDIENCE", AUDIENCE);
        env.put("WIF_EXPECTED_ACCOUNT", ACCOUNT);
        env.put("WIF_EXPECTED_FUNCTION_ARN", FUNCTION_ARN);
        env.put("WIF_EXPECTED_TENANT", "tenant-a");
        env.put("WIF_EXPECTED_APP", "project-api-wif");
        customise.accept(env);
        env.values().removeIf(v -> v == null);
        return WifValidatorConfig.parse(env::get);
    }

    private WifValidator validator(WifValidatorConfig config) {
        WifLog log = new WifLog(WifRedaction.FULL);
        return new WifValidator(config, new HttpJwksSource(issuer.url, HttpClient.newHttpClient(), clock, log), clock, log);
    }

    private String token(Consumer<Map<String, Object>> customise) {
        Map<String, Object> payload = payload(issuer.url);
        customise.accept(payload);
        return mint("ES384", "EC384_0", ec.getPrivate(), payload);
    }

    private WifValidator.Verdict check(String token) {
        return validator.validate("Bearer " + token);
    }

    private static List<String> names(WifValidator.Verdict verdict) {
        return verdict.checks().stream().map(WifValidator.Check::name).toList();
    }

    /** The reason is the first failed check; the verdict always lists all checks, the failed one among them. */
    private static void assertRejected(WifValidator.Verdict verdict, String check, int status) {
        assertThat(verdict.valid()).isFalse();
        assertThat(verdict.status()).isEqualTo(status);
        assertThat(verdict.reason()).isEqualTo(check);
        assertThat(verdict.failedChecks()).contains(check);
        assertThat(verdict.checks()).extracting(WifValidator.Check::name).containsExactlyElementsOf(WifValidator.CHECKS);
        assertThat(verdict.checks().stream().filter(c -> c.name().equals(check)).findFirst().get().result())
                .isEqualTo("fail");
    }

    // ---- accepted -------------------------------------------------------------------------------------------

    @Test
    void validEs384TokenIsAcceptedAndEveryCheckIsRecordedInOrder() {
        WifValidator.Verdict verdict = check(token(p -> { }));

        assertThat(verdict.valid()).isTrue();
        assertThat(verdict.status()).isEqualTo(200);
        assertThat(names(verdict)).containsExactly("header.authorization", "jwt.format", "jwt.alg", "jwt.kid",
                "jwt.key", "jwt.signature", "claim.iss", "claim.aud", "claim.exp", "claim.iat", "claim.lifetime",
                "claim.aws_account", "claim.function_arn", "claim.principal_tags.tenant",
                "claim.request_tags.tenant", "claim.principal_tags.app", "claim.request_tags.app");
        assertThat(verdict.checks()).allMatch(c -> c.result().equals("pass"));
        assertThat(verdict.identity()).containsEntry("aws_account", ACCOUNT)
                .containsEntry("lambda_source_function_arn", FUNCTION_ARN)
                .containsEntry("issuer", issuer.url).containsEntry("seconds_remaining", 120L);
    }

    @Test
    void validRs256TokenIsAccepted() {
        String token = mint("RS256", "RSA_0", rsa.getPrivate(), payload(issuer.url));

        assertThat(check(token).valid()).isTrue();
    }

    @Test
    void audienceAsAPlainStringIsAccepted() {
        assertThat(check(token(p -> p.put("aud", AUDIENCE))).valid()).isTrue();
    }

    @Test
    void optionalChecksThatAreNotConfiguredAreSkipped() {
        validator = validator(config(env -> {
            env.remove("WIF_EXPECTED_ACCOUNT");
            env.remove("WIF_EXPECTED_FUNCTION_ARN");
            env.remove("WIF_EXPECTED_TENANT");
            env.remove("WIF_EXPECTED_APP");
        }));

        WifValidator.Verdict verdict = check(token(p -> {
            p.remove(WifValidator.NS);
        }));

        assertThat(verdict.valid()).isTrue();
        assertThat(verdict.checks().stream().filter(c -> c.result().equals("skipped")).map(WifValidator.Check::name))
                .containsExactly("claim.aws_account", "claim.function_arn", "claim.principal_tags.tenant",
                        "claim.request_tags.tenant", "claim.principal_tags.app", "claim.request_tags.app");
    }

    // ---- header and format ----------------------------------------------------------------------------------

    @Test
    void missingOrWrongAuthorizationHeaderIsRejected() {
        assertRejected(validator.validate(null), "header.authorization", 401);
        assertRejected(validator.validate(""), "header.authorization", 401);
        assertRejected(validator.validate("Basic dXNlcjpwdw=="), "header.authorization", 401);
        assertRejected(validator.validate("Bearer "), "header.authorization", 401);
        assertThat(validator.validate("bearer " + token(p -> { })).valid()).isTrue(); // the scheme is case-insensitive
    }

    @Test
    void notAJwtIsRejected() {
        assertRejected(check("abc.def"), "jwt.format", 401);
        assertRejected(check("a.b.c.d"), "jwt.format", 401);
        assertRejected(check("%%%.%%%.%%%"), "jwt.format", 401);
        assertRejected(check(b64("not json") + "." + b64("{}") + ".AAAA"), "jwt.format", 401);
        assertRejected(check(b64("{}") + "." + b64("[1,2]") + ".AAAA"), "jwt.format", 401);
        assertRejected(check(b64("{}") + ".." + "AAAA"), "jwt.format", 401);
    }

    // ---- algorithm and key ----------------------------------------------------------------------------------

    @Test
    void algorithmNoneIsRejected() {
        Map<String, Object> header = new LinkedHashMap<>(Map.of("alg", "none", "typ", "JWT", "kid", "EC384_0"));

        assertRejected(check(mintUnsigned(header, payload(issuer.url))), "jwt.alg", 401);
    }

    @Test
    void hmacWithThePublicKeyAsSecretIsRejected() throws Exception {
        // classic algorithm confusion: HS256 signed with the issuer's public key bytes as the shared secret
        Map<String, Object> header = new LinkedHashMap<>(Map.of("alg", "HS256", "typ", "JWT", "kid", "EC384_0"));
        String signed = b64(json(header)) + "." + b64(json(payload(issuer.url)));
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(ec.getPublic().getEncoded(), "HmacSHA256"));
        String token = signed + "." + b64(mac.doFinal(signed.getBytes(StandardCharsets.US_ASCII)));

        WifValidator.Verdict verdict = check(token);

        assertRejected(verdict, "jwt.alg", 401);
        assertThat(verdict.detail()).contains("HS256");
    }

    @Test
    void missingOrUnknownKidIsRejected() {
        Map<String, Object> noKid = new LinkedHashMap<>(Map.of("alg", "ES384", "typ", "JWT"));
        assertRejected(check(mint(noKid, ec.getPrivate(), payload(issuer.url), "SHA384withECDSAinP1363Format")),
                "jwt.kid", 401);

        assertRejected(check(mint("ES384", "NOPE_0", ec.getPrivate(), payload(issuer.url))), "jwt.kid", 401);
    }

    @Test
    void anEcAlgorithmWithAnRsaKeyIsRejected() {
        // ES384 signature claimed under the RSA key's kid
        assertRejected(check(mint("ES384", "RSA_0", ec.getPrivate(), payload(issuer.url))), "jwt.key", 401);
    }

    // ---- signature ------------------------------------------------------------------------------------------

    @Test
    void tamperedSignatureIsRejected() {
        assertRejected(check(tamperSignature(token(p -> { }))), "jwt.signature", 401);
    }

    @Test
    void tamperedPayloadIsRejected() {
        String good = token(p -> { });
        String[] parts = good.split("\\.");
        Map<String, Object> other = payload(issuer.url);
        other.put("aud", List.of("example:other"));
        String forged = parts[0] + "." + b64(json(other)) + "." + parts[2];

        assertRejected(check(forged), "jwt.signature", 401);
    }

    @Test
    void signatureByAnotherKeyUnderTheRealKidIsRejected() {
        assertRejected(check(mint("ES384", "EC384_0", attacker.getPrivate(), payload(issuer.url))),
                "jwt.signature", 401);
    }

    @Test
    void aDerEncodedEcSignatureIsRejectedBecauseJwtUsesRawRs() {
        Map<String, Object> header = new LinkedHashMap<>(Map.of("alg", "ES384", "typ", "JWT", "kid", "EC384_0"));

        assertRejected(check(mint(header, ec.getPrivate(), payload(issuer.url), "SHA384withECDSA")),
                "jwt.signature", 401);
    }

    // ---- claims ---------------------------------------------------------------------------------------------

    @Test
    void wrongIssuerIsRejectedEvenWithAValidSignature() {
        assertRejected(check(token(p -> p.put("iss", "https://other.tokens.sts.global.api.aws"))), "claim.iss", 401);
    }

    @Test
    void wrongAudienceIsRejected() {
        assertRejected(check(token(p -> p.put("aud", List.of("example:other")))), "claim.aud", 401);
        assertRejected(check(token(p -> p.put("aud", "example:other"))), "claim.aud", 401);
        assertRejected(check(token(p -> p.remove("aud"))), "claim.aud", 401);
    }

    @Test
    void expirationIsStrictWithNoSkew() {
        String token = token(p -> { });   // exp = NOW + 120

        clock.set(NOW + 119);
        WifValidator.Verdict last = check(token);
        assertThat(last.valid()).isTrue();
        assertThat(last.checks().stream().filter(c -> c.name().equals("claim.exp")).findFirst().get().detail())
                .startsWith("1 s remaining");

        clock.set(NOW + 120);               // on the second of exp: "on or after exp MUST NOT be accepted"
        assertRejected(check(token), "claim.exp", 401);
        clock.set(NOW + 185);               // the 'expired' test case: sent 65 s after a 60 s token ... or later
        assertRejected(check(token), "claim.exp", 401);
    }

    @Test
    void clockSkewMakesExpirationLenient() {
        validator = validator(config(env -> env.put("WIF_CLOCK_SKEW_SECONDS", "10")));
        String token = token(p -> { });

        clock.set(NOW + 125);
        assertThat(check(token).valid()).isTrue();
        clock.set(NOW + 130);
        assertRejected(check(token), "claim.exp", 401);
    }

    @Test
    void missingExpOrIatIsRejected() {
        assertRejected(check(token(p -> p.remove("exp"))), "claim.exp", 401);
        assertRejected(check(token(p -> p.remove("iat"))), "claim.iat", 401);
        assertRejected(check(token(p -> p.put("exp", "soon"))), "claim.exp", 401);
    }

    @Test
    void issuedInTheFutureIsRejectedBeyondTheTolerance() {
        assertThat(check(token(p -> { p.put("iat", NOW + 5); p.put("exp", NOW + 100); })).valid()).isTrue();
        assertRejected(check(token(p -> { p.put("iat", NOW + 6); p.put("exp", NOW + 100); })), "claim.iat", 401);
    }

    @Test
    void lifetimeAboveTheMaximumIsRejected() {
        assertThat(check(token(p -> p.put("exp", NOW + 120))).valid()).isTrue();
        WifValidator.Verdict verdict = check(token(p -> p.put("exp", NOW + 900))); // the 'long-duration' test case
        assertRejected(verdict, "claim.lifetime", 401);
        assertThat(verdict.detail()).contains("900").contains("120");
    }

    @Test
    void wrongAccountIsRejected() {
        assertRejected(check(token(p -> ns(p).put("aws_account", "999999999999"))), "claim.aws_account", 401);
    }

    @Test
    void wrongOrMissingFunctionArnIsRejected() {
        assertRejected(check(token(p -> ns(p).put("lambda_source_function_arn",
                "arn:aws:lambda:us-east-1:123456789012:function:other"))), "claim.function_arn", 401);
        WifValidator.Verdict verdict = check(token(p -> ns(p).remove("lambda_source_function_arn")));
        assertRejected(verdict, "claim.function_arn", 401);
        assertThat(verdict.detail()).contains("no such claim");
    }

    @Test
    void theTenantMustBeTheSameAsPrincipalTagAndAsRequestTag() {
        // a caller can put any request tag; the role's own tag is what AWS' administrator controls
        assertRejected(check(token(p -> tags(p, "request_tags").put("tenant", "other"))),
                "claim.request_tags.tenant", 401);
        assertRejected(check(token(p -> tags(p, "principal_tags").put("tenant", "other"))),
                "claim.principal_tags.tenant", 401);
        assertRejected(check(token(p -> tags(p, "principal_tags").remove("tenant"))),
                "claim.principal_tags.tenant", 401);
    }

    @Test
    void theAppTagsAreChecked() {
        assertRejected(check(token(p -> tags(p, "principal_tags").put("app", "other-app"))),
                "claim.principal_tags.app", 401);
        assertRejected(check(token(p -> tags(p, "request_tags").put("app", "other-app"))),
                "claim.request_tags.app", 401);
    }

    // ---- issuer keys: caching, rotation, failure ------------------------------------------------------------

    @Test
    void keysAreCachedForTheirMaxAge() {
        String token = token(p -> { });

        check(token);
        check(token);
        assertThat(issuer.requests("discovery")).isEqualTo(1);
        assertThat(issuer.requests("jwks")).isEqualTo(1);

        clock.set(NOW + 3599);
        check(token(p -> { }));
        assertThat(issuer.requests("jwks")).as("still cached after 3599 s").isEqualTo(1);
    }

    @Test
    void expiredKeyCacheIsRefreshedAndTheDiscoveryDocumentLivesLonger() {
        check(token(p -> { }));

        clock.set(NOW + 3601); // JWKS max-age 3600 passed, discovery max-age 86400 not
        WifValidator.Verdict verdict = check(token(p -> { p.put("iat", NOW + 3601); p.put("exp", NOW + 3700); }));

        assertThat(verdict.valid()).isTrue();
        assertThat(issuer.requests("jwks")).isEqualTo(2);
        assertThat(issuer.requests("discovery")).isEqualTo(1);
    }

    @Test
    void anUnknownKidRefetchesOnceAMinuteAtMost() {
        check(token(p -> { }));
        KeyPair rotated = ecKeyPair();
        publish(Map.of("EC384_0", ec.getPublic(), "EC384_1", rotated.getPublic()));
        String newKeyToken = mint("ES384", "EC384_1", rotated.getPrivate(), payload(issuer.url));

        clock.set(NOW + 30); // too soon after the last fetch: no refetch, the new key is unknown
        assertRejected(check(newKeyToken), "jwt.kid", 401);
        assertThat(issuer.requests("jwks")).isEqualTo(1);

        clock.set(NOW + 61); // a minute passed: one refetch finds the rotated key
        WifValidator.Verdict verdict = check(mint("ES384", "EC384_1", rotated.getPrivate(),
                new LinkedHashMap<>(payload(issuer.url)) {{ put("iat", NOW + 61); put("exp", NOW + 120); }}));
        assertThat(verdict.valid()).isTrue();
        assertThat(issuer.requests("jwks")).isEqualTo(2);
    }

    @Test
    void unavailableKeysFailClosedWith503() {
        issuer.jwksStatus = 400; // what AWS answers for an issuer that is not enabled: Invalid tenant ID

        WifValidator.Verdict verdict = check(token(p -> { }));

        assertThat(verdict.valid()).isFalse();
        assertThat(verdict.status()).isEqualTo(503);
        assertThat(verdict.reason()).isEqualTo("jwks.unavailable");
        assertThat(verdict.detail()).contains("400").contains("Invalid tenant ID");
    }

    @Test
    void aDiscoveryDocumentOfAnotherIssuerIsNotTrusted() {
        issuer.discoveryIssuer = "https://other.tokens.sts.global.api.aws";

        WifValidator.Verdict verdict = check(token(p -> { }));

        assertThat(verdict.status()).isEqualTo(503);
        assertThat(verdict.detail()).contains("not the pinned");
        assertThat(issuer.requests("jwks")).as("no key fetch after a bad discovery document").isZero();
    }

    @Test
    void aJwksUriOnAnotherHostIsNotFollowed() {
        issuer.jwksUri = "http://127.0.0.1:" + issuer.server.getAddress().getPort() + "/.well-known/jwks.json";

        WifValidator.Verdict verdict = check(token(p -> { }));

        assertThat(verdict.status()).isEqualTo(503);
        assertThat(verdict.detail()).contains("differs from the issuer host");
        assertThat(issuer.requests("jwks")).isZero();
    }

    @Test
    void unreachableIssuerFailsClosed() {
        issuer.close();

        WifValidator.Verdict verdict = check(token(p -> { }));

        assertThat(verdict.status()).isEqualTo(503);
        assertThat(verdict.reason()).isEqualTo("jwks.unavailable");
    }

    // ---- all checks always run ------------------------------------------------------------------------------

    @Test
    void allChecksRunEvenWhenSeveralFail() {
        // a forged, expired token for the wrong audience, issuer and account: everything wrong at once
        String forged = tamperSignature(token(p -> {
            p.put("aud", List.of("example:other"));
            p.put("iss", "https://evil.tokens.sts.global.api.aws");
            p.put("iat", NOW - 1000);
            p.put("exp", NOW - 900);
            ns(p).put("aws_account", "999999999999");
        }));

        WifValidator.Verdict verdict = check(forged);

        assertThat(verdict.valid()).isFalse();
        assertThat(verdict.status()).isEqualTo(401);
        assertThat(verdict.checks()).extracting(WifValidator.Check::name).containsExactlyElementsOf(WifValidator.CHECKS);
        assertThat(verdict.failedChecks()).containsExactly("jwt.signature", "claim.iss", "claim.aud", "claim.exp",
                "claim.aws_account");
        assertThat(verdict.reason()).isEqualTo("jwt.signature");
        // what passed still passed
        assertThat(verdict.checks().stream().filter(c -> c.result().equals("pass")).map(WifValidator.Check::name))
                .contains("header.authorization", "jwt.format", "jwt.alg", "jwt.kid", "jwt.key", "claim.iat",
                        "claim.function_arn", "claim.principal_tags.tenant");
    }

    @Test
    void claimsAreEvaluatedEvenWhenTheAlgorithmIsRefused() {
        Map<String, Object> header = new LinkedHashMap<>(Map.of("alg", "none", "typ", "JWT", "kid", "EC384_0"));
        Map<String, Object> payload = payload(issuer.url);
        payload.put("aud", "example:other");

        WifValidator.Verdict verdict = check(mintUnsigned(header, payload));

        assertThat(verdict.failedChecks()).containsExactly("jwt.alg", "claim.aud");
        assertThat(result(verdict, "jwt.kid")).isEqualTo("pass");
        assertThat(result(verdict, "jwt.key")).isEqualTo("not_evaluated");
        assertThat(result(verdict, "jwt.signature")).isEqualTo("not_evaluated");
        assertThat(detail(verdict, "jwt.signature")).contains("jwt.alg");
        assertThat(result(verdict, "claim.iss")).isEqualTo("pass");
    }

    @Test
    void withoutATokenEveryOtherCheckIsReportedAsNotEvaluatedWithTheReason() {
        WifValidator.Verdict verdict = validator.validate(null);

        assertThat(verdict.checks()).hasSize(17);
        assertThat(verdict.failedChecks()).containsExactly("header.authorization");
        assertThat(verdict.checks().stream().filter(c -> c.result().equals("not_evaluated"))).hasSize(16)
                .allMatch(c -> c.detail().equals("there is no token"));
    }

    @Test
    void anUnreadableTokenLeavesTheRestNotEvaluated() {
        WifValidator.Verdict verdict = check("abc.def");

        assertThat(verdict.failedChecks()).containsExactly("jwt.format");
        assertThat(verdict.checks().stream().filter(c -> c.result().equals("not_evaluated"))).hasSize(15)
                .allMatch(c -> c.detail().equals("the token is not a readable JWT"));
    }

    @Test
    void aMissingExpiryLeavesTheLifetimeNotEvaluated() {
        WifValidator.Verdict verdict = check(token(p -> p.remove("exp")));

        assertThat(verdict.failedChecks()).containsExactly("claim.exp");
        assertThat(result(verdict, "claim.lifetime")).isEqualTo("not_evaluated");
        assertThat(detail(verdict, "claim.lifetime")).contains("exp or iat is missing");
        assertThat(verdict.valid()).isFalse();
    }

    @Test
    void unavailableKeysStillEvaluateEveryClaimAndAreOnlyA503WhenNothingElseFails() {
        issuer.jwksStatus = 400;

        WifValidator.Verdict clean = check(token(p -> { }));
        assertThat(clean.status()).isEqualTo(503);
        assertThat(clean.failedChecks()).containsExactly("jwt.kid");
        assertThat(result(clean, "claim.aud")).isEqualTo("pass");
        assertThat(result(clean, "jwt.signature")).isEqualTo("not_evaluated");

        WifValidator.Verdict withOtherFailure = check(token(p -> p.put("aud", "example:other")));
        assertThat(withOtherFailure.status()).as("a token that is wrong anyway is simply rejected").isEqualTo(401);
        assertThat(withOtherFailure.failedChecks()).containsExactly("jwt.kid", "claim.aud");
    }

    private static String result(WifValidator.Verdict verdict, String name) {
        return verdict.checks().stream().filter(c -> c.name().equals(name)).findFirst().get().result();
    }

    private static String detail(WifValidator.Verdict verdict, String name) {
        return verdict.checks().stream().filter(c -> c.name().equals(name)).findFirst().get().detail();
    }

    // ---- logging --------------------------------------------------------------------------------------------

    private JsonNode line(int index) throws Exception {
        return MAPPER.readTree(encoder.encode(appender.list.get(index)));
    }

    @Test
    void everyCheckAndTheDecisionAreLogged() throws Exception {
        check(token(p -> { }));

        List<String> stages = new ArrayList<>();
        List<String> checkNames = new ArrayList<>();
        for (int i = 0; i < appender.list.size(); i++) {
            JsonNode l = line(i);
            stages.add(l.get("wif.stage").asText());
            if (l.get("wif.stage").asText().equals("ec2.check")) {
                checkNames.add(l.get("wif.check").asText());
                assertThat(l.get("wif.check.result").asText()).isEqualTo("pass");
            }
        }
        assertThat(checkNames).hasSize(17).startsWith("header.authorization", "jwt.format", "jwt.alg", "jwt.kid");
        assertThat(stages.get(stages.size() - 1)).isEqualTo("ec2.decision");
        JsonNode decision = line(appender.list.size() - 1);
        assertThat(decision.get("wif.valid").asBoolean()).isTrue();
        assertThat(decision.get("wif.identity").get("aws_account").asText()).isEqualTo(ACCOUNT);
        // the key lookups appear between the kid check and the signature: discovery, then jwks
        assertThat(stages).containsSubsequence("ec2.check", "ec2.jwks", "ec2.jwks", "ec2.check");
    }

    @Test
    void aRejectionIsLoggedAsAWarningWithTheFailedCheck() throws Exception {
        check(tamperSignature(token(p -> { })));

        JsonNode failed = null;
        for (int i = 0; i < appender.list.size(); i++) {
            JsonNode l = line(i);
            if (l.get("wif.stage").asText().equals("ec2.check") && l.get("wif.check").asText().equals("jwt.signature")) {
                failed = l;
            }
        }
        assertThat(failed).isNotNull();
        assertThat(failed.get("wif.check.result").asText()).isEqualTo("fail");
        assertThat(failed.get("level").asText()).isEqualTo("WARN");

        JsonNode decision = line(appender.list.size() - 1);
        assertThat(decision.get("wif.stage").asText()).isEqualTo("ec2.decision");
        assertThat(decision.get("wif.valid").asBoolean()).isFalse();
        assertThat(decision.get("wif.reason").asText()).isEqualTo("jwt.signature");
        assertThat(decision.get("wif.failed_checks").toString()).isEqualTo("[\"jwt.signature\"]");
        assertThat(decision.get("level").asText()).isEqualTo("WARN");
    }

    @Test
    void theDecisionLineCarriesTheWholeTokenItsDecodedPartsAndEveryResult() throws Exception {
        String token = tamperSignature(token(p -> p.put("aud", "example:other")));
        WifValidator.Verdict verdict = check(token);

        JsonNode decision = line(appender.list.size() - 1);
        assertThat(decision.get("wif.stage").asText()).isEqualTo("ec2.decision");
        assertThat(decision.get("wif.token").asText()).as("the whole token, signature included").isEqualTo(token);
        assertThat(decision.get("token.header").get("alg").asText()).isEqualTo("ES384");
        assertThat(decision.get("token.header").get("kid").asText()).isEqualTo("EC384_0");
        assertThat(decision.get("token.claims").get("aud").asText()).isEqualTo("example:other");
        assertThat(decision.get("token.claims").get(WifValidator.NS).get("aws_account").asText()).isEqualTo(ACCOUNT);
        JsonNode checks = decision.get("wif.checks");
        assertThat(checks).hasSize(17);
        for (int i = 0; i < 17; i++) {
            assertThat(checks.get(i).get("name").asText()).isEqualTo(WifValidator.CHECKS.get(i));
            assertThat(checks.get(i).get("result").asText()).isEqualTo(verdict.checks().get(i).result());
            assertThat(checks.get(i).get("detail").asText()).isEqualTo(verdict.checks().get(i).detail());
        }
        assertThat(decision.get("wif.failed_checks").toString()).isEqualTo("[\"jwt.signature\",\"claim.aud\"]");
    }

    @Test
    void theDecisionOfAnAcceptedTokenAlsoCarriesTheWholeToken() throws Exception {
        String token = token(p -> { });
        check(token);

        JsonNode decision = line(appender.list.size() - 1);
        assertThat(decision.get("wif.valid").asBoolean()).isTrue();
        assertThat(decision.get("wif.token").asText()).isEqualTo(token);
        assertThat(decision.get("wif.checks")).hasSize(17);
        assertThat(decision.get("wif.failed_checks")).isEmpty();
    }

    @Test
    void theDecisionLogsTheCompleteTokenEvenWithALoggerThatCutsTokens() throws Exception {
        // a WifLog set to 8 signature characters (what the Lambda side may use) cuts the Authorization header in
        // ec2.received, but the validator's decision line carries the token complete regardless
        WifLog cutting = new WifLog(8);
        WifValidator cuttingValidator = new WifValidator(config(c -> { }),
                new HttpJwksSource(issuer.url, HttpClient.newHttpClient(), clock, cutting), clock, cutting);
        String token = token(p -> { });

        cuttingValidator.validate("Bearer " + token);

        JsonNode decision = line(appender.list.size() - 1);
        assertThat(decision.get("wif.stage").asText()).isEqualTo("ec2.decision");
        assertThat(decision.get("wif.token").asText()).isEqualTo(token);
        assertThat(decision.get("wif.token").asText()).doesNotContain("…");
    }

    @Test
    void jwksLookupsLogCacheStatusAndKeyIds() throws Exception {
        check(token(p -> { }));
        check(token(p -> { }));

        List<JsonNode> lookups = new ArrayList<>();
        for (int i = 0; i < appender.list.size(); i++) {
            if (line(i).get("wif.stage").asText().equals("ec2.jwks")) {
                lookups.add(line(i));
            }
        }
        assertThat(lookups).hasSize(3); // discovery miss, jwks miss, jwks hit
        assertThat(lookups.get(0).get("wif.jwks.kind").asText()).isEqualTo("discovery");
        assertThat(lookups.get(0).get("wif.jwks.cache").asText()).isEqualTo("miss");
        assertThat(lookups.get(1).get("wif.jwks.kind").asText()).isEqualTo("jwks");
        assertThat(lookups.get(1).get("wif.jwks.cache").asText()).isEqualTo("miss");
        assertThat(lookups.get(1).get("http.response.status_code").asInt()).isEqualTo(200);
        assertThat(lookups.get(1).get("wif.jwks.kids").toString()).contains("EC384_0").contains("RSA_0");
        assertThat(lookups.get(2).get("wif.jwks.cache").asText()).isEqualTo("hit");
    }
}
