package com.example.projectapi.wif;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WifValidatorConfigTest {

    private static WifValidatorConfig parse(Map<String, String> env) {
        return WifValidatorConfig.parse(env::get);
    }

    @Test
    void notConfiguredWithoutIssuer() {
        assertThat(parse(Map.of())).isNull();
        assertThat(parse(Map.of("WIF_ISSUER", "  ", "WIF_AUDIENCE", "x"))).isNull();
    }

    @Test
    void anIssuerWithoutAudienceFailsLoudly() {
        assertThatThrownBy(() -> parse(Map.of("WIF_ISSUER", "https://a.tokens.sts.global.api.aws")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("WIF_AUDIENCE");
    }

    @Test
    void theIssuerMustBeHttpsExceptOnLocalhost() {
        assertThatThrownBy(() -> parse(Map.of("WIF_ISSUER", "http://evil.example.com", "WIF_AUDIENCE", "x")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("https");
        assertThat(parse(Map.of("WIF_ISSUER", "http://localhost:8080", "WIF_AUDIENCE", "x"))).isNotNull();
        assertThat(parse(Map.of("WIF_ISSUER", "http://127.0.0.1:8080", "WIF_AUDIENCE", "x"))).isNotNull();
    }

    @Test
    void defaultsAreStrict() {
        WifValidatorConfig config = parse(Map.of("WIF_ISSUER", "https://a.tokens.sts.global.api.aws/",
                "WIF_AUDIENCE", " example:x "));

        assertThat(config.issuer()).isEqualTo("https://a.tokens.sts.global.api.aws");
        assertThat(config.audience()).isEqualTo("example:x");
        assertThat(config.maxLifetimeSeconds()).isEqualTo(120);
        assertThat(config.clockSkewSeconds()).isZero();
        assertThat(config.iatToleranceSeconds()).isEqualTo(5);
        assertThat(config.expectedAccount()).isNull();
        assertThat(config.expectedFunctionArn()).isNull();
        assertThat(config.expectedTenant()).isNull();
        assertThat(config.expectedApp()).isNull();
    }

    @Test
    void readsEverySetting() {
        WifValidatorConfig config = parse(Map.of("WIF_ISSUER", "https://a.tokens.sts.global.api.aws",
                "WIF_AUDIENCE", "example:x", "WIF_EXPECTED_ACCOUNT", "123", "WIF_EXPECTED_FUNCTION_ARN", "arn:f",
                "WIF_EXPECTED_TENANT", "t", "WIF_EXPECTED_APP", "a", "WIF_MAX_LIFETIME_SECONDS", "300",
                "WIF_CLOCK_SKEW_SECONDS", "2", "WIF_IAT_TOLERANCE_SECONDS", "9"));

        assertThat(config.expectedAccount()).isEqualTo("123");
        assertThat(config.expectedFunctionArn()).isEqualTo("arn:f");
        assertThat(config.expectedTenant()).isEqualTo("t");
        assertThat(config.expectedApp()).isEqualTo("a");
        assertThat(config.maxLifetimeSeconds()).isEqualTo(300);
        assertThat(config.clockSkewSeconds()).isEqualTo(2);
        assertThat(config.iatToleranceSeconds()).isEqualTo(9);
    }
}
