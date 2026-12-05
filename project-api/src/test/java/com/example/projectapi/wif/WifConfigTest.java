package com.example.projectapi.wif;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WifConfigTest {

    @Test
    void notConfiguredWithoutTargetOrAudiences() {
        assertThat(WifConfig.parse(Map.of())).isNull();
        assertThat(WifConfig.parse(Map.of("WIF_TARGET_URL", "http://10.0.1.25:5000"))).isNull();
        assertThat(WifConfig.parse(Map.of("WIF_AUDIENCES", "example:x"))).isNull();
        assertThat(WifConfig.parse(Map.of("WIF_TARGET_URL", " ", "WIF_AUDIENCES", "x"))).isNull();
    }

    @Test
    void defaultsAreTwoMinutesEs384AndNoTags() {
        WifConfig config = WifConfig.parse(Map.of("WIF_TARGET_URL", "http://10.0.1.25:5000/", "WIF_AUDIENCES", "example:x"));

        assertThat(config.targetUrl()).isEqualTo("http://10.0.1.25:5000");
        assertThat(config.audiences()).containsExactly("example:x");
        assertThat(config.durationSeconds()).isEqualTo(120);
        assertThat(config.algorithm()).isEqualTo("ES384");
        assertThat(config.requestTags()).isEmpty();
    }

    @Test
    void parsesAllSettings() {
        WifConfig config = WifConfig.parse(Map.of(
                "WIF_TARGET_URL", "http://ec2-1-2-3-4.compute.amazonaws.com:5000",
                "WIF_AUDIENCES", "example:tenant-a, https://tenant-a.example.com ,",
                "WIF_DURATION", "300",
                "WIF_REQUEST_TAGS", "tenant=tenant-a,app=project-api-wif, bad ,k=a=b",
                "WIF_ALG", "RS256"));

        assertThat(config.audiences()).containsExactly("example:tenant-a", "https://tenant-a.example.com");
        assertThat(config.durationSeconds()).isEqualTo(300);
        assertThat(config.algorithm()).isEqualTo("RS256");
        assertThat(config.requestTags()).containsExactly(
                Map.entry("tenant", "tenant-a"), Map.entry("app", "project-api-wif"), Map.entry("k", "a=b"));
        assertThat(List.copyOf(config.requestTags().keySet())).containsExactly("tenant", "app", "k");
    }

    @Test
    void aDurationThatIsNotANumberFailsLoudly() {
        assertThatThrownBy(() -> WifConfig.parse(Map.of("WIF_TARGET_URL", "http://x", "WIF_AUDIENCES", "a",
                "WIF_DURATION", "two minutes"))).isInstanceOf(NumberFormatException.class);
    }
}
