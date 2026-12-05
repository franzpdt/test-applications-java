package com.example.projectapi.wif;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Validates an AWS outbound-identity-federation token ({@code Authorization: Bearer <jwt>}) against the pinned
 * issuer, with the JDK's own signature support, no JWT library.
 * <p>
 * <b>Every check always runs.</b> A failure does not end the validation: all checks that can be evaluated are, so the
 * result shows everything that is wrong with a token at once. A check that cannot be evaluated because something it
 * needs is missing (no token, no readable payload, no key) is reported as {@code not_evaluated} with the reason. Each
 * check is logged as {@code ec2.check} as it runs, and the verdict as {@code ec2.decision}, together with the whole
 * token, its decoded header and claims and all check results. The checks, in this order:
 * <pre>
 * header.authorization   a Bearer token is present
 * jwt.format             three base64url parts, header and payload are JSON
 * jwt.alg                alg is ES384 or RS256 (never "none", never HS*)
 * jwt.kid                the header names a key, and the issuer's key set has it
 * jwt.key                the key type fits the algorithm (EC P-384 / RSA of 2048+ bits)
 * jwt.signature          the signature is valid
 * claim.iss              equals the pinned issuer
 * claim.aud              contains the pinned audience
 * claim.exp              not expired (tolerance WIF_CLOCK_SKEW_SECONDS, default 0)
 * claim.iat              not issued in the future (tolerance WIF_IAT_TOLERANCE_SECONDS)
 * claim.lifetime         exp - iat at most WIF_MAX_LIFETIME_SECONDS
 * claim.aws_account      equals WIF_EXPECTED_ACCOUNT          (skipped if not set)
 * claim.function_arn     equals WIF_EXPECTED_FUNCTION_ARN     (skipped if not set)
 * claim.principal_tags.tenant / claim.request_tags.tenant   equal WIF_EXPECTED_TENANT   (skipped if not set)
 * claim.principal_tags.app    / claim.request_tags.app      equal WIF_EXPECTED_APP      (skipped if not set)
 * </pre>
 * The claims are evaluated even when the signature is wrong, so the verdict shows what a forged token claims; they are
 * not trusted for that reason. The request tags are chosen by the caller; they are only trustworthy because the check
 * also requires the same value as a principal tag (a tag on the IAM role, set by whoever administers the account).
 */
public final class WifValidator {

    static final String NS = "https://sts.amazonaws.com/";
    private static final Map<String, String> KEY_TYPE_OF_ALG = Map.of("ES384", "EC", "RS256", "RSA");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** All checks in the order they run. */
    static final List<String> CHECKS = List.of("header.authorization", "jwt.format", "jwt.alg", "jwt.kid", "jwt.key",
            "jwt.signature", "claim.iss", "claim.aud", "claim.exp", "claim.iat", "claim.lifetime", "claim.aws_account",
            "claim.function_arn", "claim.principal_tags.tenant", "claim.request_tags.tenant",
            "claim.principal_tags.app", "claim.request_tags.app");

    /** One check: {@code result} is pass, fail, skipped (not configured) or not_evaluated (a prerequisite failed). */
    public record Check(String name, String result, String detail) {
    }

    /**
     * The verdict: HTTP status (200, 401, 503), the first failed check as {@code reason}, all failed checks, all
     * checks (always the full list) and, if valid, the identity.
     */
    public record Verdict(int status, boolean valid, String reason, String detail, List<String> failedChecks,
                          List<Check> checks, Map<String, Object> identity) {
    }

    private final WifValidatorConfig config;
    private final JwksSource jwks;
    private final Clock clock;
    private final WifLog wifLog;

    public WifValidator(WifValidatorConfig config, JwksSource jwks, Clock clock, WifLog wifLog) {
        this.config = config;
        this.jwks = jwks;
        this.clock = clock;
        this.wifLog = wifLog;
    }

    /** @param authorization the value of the Authorization header, or null */
    public Verdict validate(String authorization) {
        List<Check> checks = new ArrayList<>();

        // header.authorization
        String token = null;
        if (authorization == null || authorization.isBlank()) {
            add(checks, "header.authorization", "fail", "no Authorization header");
        } else if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7) || authorization.length() <= 7) {
            add(checks, "header.authorization", "fail", "the Authorization header is not 'Bearer <token>'");
        } else {
            token = authorization.substring(7).trim();
            add(checks, "header.authorization", "pass", "Bearer token present (" + token.length() + " characters)");
        }
        if (token == null) {
            return finish(checks, null, null, null, false, "there is no token");
        }

        // jwt.format
        String[] parts = token.split("\\.", -1);
        JsonNode header;
        JsonNode payload;
        byte[] signature;
        try {
            if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
                throw new IllegalArgumentException("expected three non-empty parts, found " + parts.length);
            }
            Base64.Decoder decoder = Base64.getUrlDecoder();
            header = MAPPER.readTree(decoder.decode(parts[0]));
            payload = MAPPER.readTree(decoder.decode(parts[1]));
            signature = decoder.decode(parts[2]);
            if (!header.isObject() || !payload.isObject()) {
                throw new IllegalArgumentException("header and payload must be JSON objects");
            }
        } catch (Exception e) {
            add(checks, "jwt.format", "fail", "not a JWT: " + e.getMessage());
            return finish(checks, token, null, null, false, "the token is not a readable JWT");
        }
        add(checks, "jwt.format", "pass", "three parts; header " + header + ", signature " + signature.length + " bytes");

        // jwt.alg
        String alg = header.path("alg").asText("");
        boolean algOk = KEY_TYPE_OF_ALG.containsKey(alg);
        if (algOk) {
            add(checks, "jwt.alg", "pass", alg + " is allowed");
        } else {
            add(checks, "jwt.alg", "fail", "algorithm '" + alg + "' is not allowed (allowed: ES384, RS256)");
        }

        // jwt.kid
        String kid = header.path("kid").asText("");
        JwksSource.Jwk key = null;
        boolean jwksDown = false;
        if (kid.isEmpty()) {
            add(checks, "jwt.kid", "fail", "the header has no kid");
        } else {
            try {
                key = jwks.key(kid);
                if (key == null) {
                    add(checks, "jwt.kid", "fail", "the issuer has no key '" + kid + "'");
                } else {
                    add(checks, "jwt.kid", "pass", "key '" + kid + "' found (" + key.kty() + ")");
                }
            } catch (IOException e) {
                jwksDown = true;
                add(checks, "jwt.kid", "fail", "the issuer's keys are not available: " + e.getMessage());
            }
        }

        // jwt.key
        boolean keyOk = false;
        if (key == null) {
            add(checks, "jwt.key", "not_evaluated", "there is no key (jwt.kid failed)");
        } else if (!algOk) {
            add(checks, "jwt.key", "not_evaluated", "the algorithm is not allowed (jwt.alg failed)");
        } else if (!KEY_TYPE_OF_ALG.get(alg).equals(key.kty())) {
            add(checks, "jwt.key", "fail", alg + " needs a " + KEY_TYPE_OF_ALG.get(alg) + " key, but '" + kid
                    + "' is " + key.kty());
        } else if (key.kty().equals("RSA") && key.bits() < 2048) {
            add(checks, "jwt.key", "fail", "RSA key of " + key.bits() + " bits is too small");
        } else {
            keyOk = true;
            add(checks, "jwt.key", "pass", key.kty() + (key.crv() != null ? " " + key.crv() : " " + key.bits() + " bits")
                    + " fits " + alg);
        }

        // jwt.signature
        if (!keyOk) {
            add(checks, "jwt.signature", "not_evaluated", "there is no usable key for the algorithm (jwt.alg, jwt.kid or jwt.key failed)");
        } else if (signatureValid(alg, key, parts[0] + "." + parts[1], signature)) {
            add(checks, "jwt.signature", "pass", "valid " + alg + " signature of key '" + kid + "'");
        } else {
            add(checks, "jwt.signature", "fail", "the signature does not match the issuer's key '" + kid + "'");
        }

        // claim.iss
        String iss = payload.path("iss").asText("");
        if (config.issuer().equals(iss)) {
            add(checks, "claim.iss", "pass", "equals the pinned issuer");
        } else {
            add(checks, "claim.iss", "fail", "issuer '" + iss + "' is not the trusted '" + config.issuer() + "'");
        }

        // claim.aud
        JsonNode aud = payload.path("aud");
        if (audienceContains(aud, config.audience())) {
            add(checks, "claim.aud", "pass", "audience " + aud + " contains '" + config.audience() + "'");
        } else {
            add(checks, "claim.aud", "fail", "audience " + aud + " does not contain '" + config.audience() + "'");
        }

        // claim.exp
        long now = clock.instant().getEpochSecond();
        boolean hasExp = payload.path("exp").isNumber();
        long exp = hasExp ? payload.path("exp").asLong() : 0;
        if (!hasExp) {
            add(checks, "claim.exp", "fail", "the token has no exp");
        } else if (now >= exp + config.clockSkewSeconds()) {
            add(checks, "claim.exp", "fail", "expired " + (now - exp) + " s ago (exp " + Instant.ofEpochSecond(exp)
                    + ", skew " + config.clockSkewSeconds() + " s)");
        } else {
            add(checks, "claim.exp", "pass", (exp - now) + " s remaining (exp " + Instant.ofEpochSecond(exp)
                    + ", skew " + config.clockSkewSeconds() + " s)");
        }

        // claim.iat
        boolean hasIat = payload.path("iat").isNumber();
        long iat = hasIat ? payload.path("iat").asLong() : 0;
        if (!hasIat) {
            add(checks, "claim.iat", "fail", "the token has no iat");
        } else if (iat > now + config.iatToleranceSeconds()) {
            add(checks, "claim.iat", "fail", "issued " + (iat - now) + " s in the future (tolerance "
                    + config.iatToleranceSeconds() + " s)");
        } else {
            add(checks, "claim.iat", "pass", "issued " + (now - iat) + " s ago");
        }

        // claim.lifetime
        if (!hasExp || !hasIat) {
            add(checks, "claim.lifetime", "not_evaluated", "exp or iat is missing");
        } else if (exp - iat > config.maxLifetimeSeconds()) {
            add(checks, "claim.lifetime", "fail", "lifetime " + (exp - iat) + " s exceeds the maximum of "
                    + config.maxLifetimeSeconds() + " s");
        } else {
            add(checks, "claim.lifetime", "pass", "lifetime " + (exp - iat) + " s, maximum "
                    + config.maxLifetimeSeconds() + " s");
        }

        // AWS identity claims
        JsonNode ns = payload.path(NS);
        expect(checks, "claim.aws_account", config.expectedAccount(), ns.path("aws_account"));
        expect(checks, "claim.function_arn", config.expectedFunctionArn(), ns.path("lambda_source_function_arn"));
        for (String tag : new String[] {"tenant", "app"}) {
            String expected = tag.equals("tenant") ? config.expectedTenant() : config.expectedApp();
            for (String source : new String[] {"principal_tags", "request_tags"}) {
                expect(checks, "claim." + source + "." + tag, expected, ns.path(source).path(tag));
            }
        }
        return finish(checks, token, header, payload, jwksDown, null);
    }

    /**
     * Builds and logs the verdict. Every check that has not run yet is added as not_evaluated with the reason.
     * 503 only if the issuer's keys were unavailable and nothing else failed; any other failure is a 401.
     */
    private Verdict finish(List<Check> checks, String token, JsonNode header, JsonNode payload, boolean jwksDown,
                           String notEvaluatedReason) {
        for (String name : CHECKS) {
            if (checks.stream().noneMatch(c -> c.name().equals(name))) {
                add(checks, name, "not_evaluated", notEvaluatedReason);
            }
        }
        List<String> failed = checks.stream().filter(c -> c.result().equals("fail")).map(Check::name).toList();
        boolean valid = failed.isEmpty() && checks.stream().noneMatch(c -> c.result().equals("not_evaluated"));
        boolean unavailableOnly = jwksDown && failed.stream().allMatch(n -> n.equals("jwt.kid"));
        int status = valid ? 200 : unavailableOnly ? 503 : 401;
        String reason = valid ? null : unavailableOnly ? "jwks.unavailable" : failed.get(0);
        String detail = valid ? null : checks.stream().filter(c -> c.name().equals(failed.isEmpty() ? "" : failed.get(0)))
                .map(Check::detail).findFirst().orElse(reason);

        Map<String, Object> identity = null;
        if (valid) {
            JsonNode ns = payload.path(NS);
            identity = new LinkedHashMap<>();
            identity.put("sub", payload.path("sub").asText(null));
            identity.put("aws_account", ns.path("aws_account").asText(null));
            identity.put("lambda_source_function_arn", ns.path("lambda_source_function_arn").asText(null));
            identity.put("principal_tags", MAPPER.convertValue(ns.path("principal_tags"), Object.class));
            identity.put("request_tags", MAPPER.convertValue(ns.path("request_tags"), Object.class));
            identity.put("audience", MAPPER.convertValue(payload.path("aud"), Object.class));
            identity.put("issuer", payload.path("iss").asText(null));
            identity.put("jti", payload.path("jti").asText(null));
            long exp = payload.path("exp").asLong();
            identity.put("expires_at", Instant.ofEpochSecond(exp).toString());
            identity.put("seconds_remaining", exp - clock.instant().getEpochSecond());
        }
        wifLog.ec2Decision(status, valid, reason, failed, checks, identity, token,
                header == null ? null : MAPPER.convertValue(header, Object.class),
                payload == null ? null : MAPPER.convertValue(payload, Object.class));
        return new Verdict(status, valid, reason, detail, failed, checks, identity);
    }

    private static boolean audienceContains(JsonNode aud, String expected) {
        if (aud.isTextual()) {
            return aud.asText().equals(expected);
        }
        if (aud.isArray()) {
            for (JsonNode a : aud) {
                if (a.isTextual() && a.asText().equals(expected)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean signatureValid(String alg, JwksSource.Jwk key, String signedPart, byte[] signature) {
        try {
            if (alg.equals("ES384") && signature.length != 96) {
                return false; // raw r||s of two 48-byte integers; a DER signature is not accepted
            }
            Signature verifier = Signature.getInstance(
                    alg.equals("ES384") ? "SHA384withECDSAinP1363Format" : "SHA256withRSA");
            verifier.initVerify(key.key());
            verifier.update(signedPart.getBytes(StandardCharsets.US_ASCII));
            return verifier.verify(signature);
        } catch (Exception e) {
            return false;
        }
    }

    /** An optional equality check: skipped if nothing is expected. */
    private void expect(List<Check> checks, String name, String expected, JsonNode actual) {
        if (expected == null) {
            add(checks, name, "skipped", "not configured");
        } else if (actual.isMissingNode() || actual.isNull()) {
            add(checks, name, "fail", "the token has no such claim (expected '" + expected + "')");
        } else if (!expected.equals(actual.asText())) {
            add(checks, name, "fail", "'" + actual.asText() + "' is not the expected '" + expected + "'");
        } else {
            add(checks, name, "pass", "'" + expected + "'");
        }
    }

    private void add(List<Check> checks, String name, String result, String detail) {
        checks.add(new Check(name, result, detail));
        wifLog.ec2Check(name, result, detail);
    }
}
