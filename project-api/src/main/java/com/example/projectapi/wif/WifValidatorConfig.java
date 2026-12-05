package com.example.projectapi.wif;

import java.net.URI;
import java.util.function.Function;

/**
 * Settings of the validating endpoint {@code GET /api/wif/whoami}, from environment variables. The endpoint exists
 * only when {@code WIF_ISSUER} is set.
 * <pre>
 * WIF_ISSUER                  the trusted issuer URL, pinned: https://&lt;uuid&gt;.tokens.sts.global.api.aws   (activates the endpoint)
 * WIF_AUDIENCE                the audience the token must contain                                          (required with WIF_ISSUER)
 * WIF_EXPECTED_ACCOUNT        required AWS account ID (claim aws_account)                                  (optional)
 * WIF_EXPECTED_FUNCTION_ARN   required Lambda function ARN (claim lambda_source_function_arn)             (optional)
 * WIF_EXPECTED_TENANT         required value of tenant in principal_tags and request_tags               (optional)
 * WIF_EXPECTED_APP            required value of app in principal_tags and request_tags                  (optional)
 * WIF_MAX_LIFETIME_SECONDS    longest accepted exp - iat                                                   (default 120)
 * WIF_CLOCK_SKEW_SECONDS      tolerance for exp                                                            (default 0)
 * WIF_IAT_TOLERANCE_SECONDS   how far in the future iat may lie                                            (default 5)
 * </pre>
 * Optional checks that are not configured are logged as skipped.
 */
public record WifValidatorConfig(String issuer, String audience, String expectedAccount, String expectedFunctionArn,
                                 String expectedTenant, String expectedApp, int maxLifetimeSeconds,
                                 int clockSkewSeconds, int iatToleranceSeconds) {

    /** The configuration, or null if {@code WIF_ISSUER} is not set. Fails if it is set but unusable. */
    public static WifValidatorConfig parse(Function<String, String> get) {
        String issuer = blankToNull(get.apply("WIF_ISSUER"));
        if (issuer == null) {
            return null;
        }
        issuer = issuer.trim().replaceAll("/+$", "");
        URI uri = URI.create(issuer);
        boolean local = "localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost());
        if (!"https".equals(uri.getScheme()) && !(local && "http".equals(uri.getScheme()))) {
            throw new IllegalArgumentException("WIF_ISSUER must be an https URL (http only for localhost): " + issuer);
        }
        String audience = blankToNull(get.apply("WIF_AUDIENCE"));
        if (audience == null) {
            throw new IllegalStateException("WIF_ISSUER is set but WIF_AUDIENCE is not: the audience must be pinned too");
        }
        return new WifValidatorConfig(issuer, audience.trim(), trimmed(get.apply("WIF_EXPECTED_ACCOUNT")),
                trimmed(get.apply("WIF_EXPECTED_FUNCTION_ARN")), trimmed(get.apply("WIF_EXPECTED_TENANT")),
                trimmed(get.apply("WIF_EXPECTED_APP")), intOr(get.apply("WIF_MAX_LIFETIME_SECONDS"), 120),
                intOr(get.apply("WIF_CLOCK_SKEW_SECONDS"), 0), intOr(get.apply("WIF_IAT_TOLERANCE_SECONDS"), 5));
    }

    private static int intOr(String value, int fallback) {
        return blankToNull(value) == null ? fallback : Integer.parseInt(value.trim());
    }

    private static String trimmed(String value) {
        return blankToNull(value) == null ? null : value.trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
