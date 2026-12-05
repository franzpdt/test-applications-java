package com.example.projectapi.wif;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class WifRedactionTest {

    private static final String JWT = "eyJhbGciOiJFUzM4NCJ9.eyJzdWIiOiJ4In0.abcdefghijklmnopqrstuvwxyz0123456789_-";

    @Test
    void headersLoseSessionTokenCredentialsAndSignature() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", "application/x-www-form-urlencoded; charset=utf-8");
        headers.put("host", "sts.us-east-1.amazonaws.com");
        headers.put("x-amz-security-token", "IQoJb3JpZ2luX2VjEXAMPLE");
        headers.put("authorization", "AWS4-HMAC-SHA256 Credential=ASIAEXAMPLE123/20261205/us-east-1/sts/aws4_request, "
                + "SignedHeaders=content-type;host;x-amz-date;x-amz-security-token, Signature=0123456789abcdef");

        Map<String, String> out = WifRedaction.headers(headers);

        assertThat(out).containsEntry("x-amz-security-token", "<redacted>");
        assertThat(out.get("authorization")).isEqualTo(
                "AWS4-HMAC-SHA256 Credential=<redacted>/20261205/us-east-1/sts/aws4_request, "
                        + "SignedHeaders=content-type;host;x-amz-date;x-amz-security-token, Signature=<redacted>");
        assertThat(out).containsEntry("content-type", "application/x-www-form-urlencoded; charset=utf-8")
                .containsEntry("host", "sts.us-east-1.amazonaws.com");
        assertThat(out.keySet()).containsExactlyElementsOf(headers.keySet());
    }

    @Test
    void headerNamesAreMatchedCaseInsensitively() {
        Map<String, String> out = WifRedaction.headers(Map.of("X-Amz-Security-Token", "secret"));
        assertThat(out).containsEntry("X-Amz-Security-Token", "<redacted>");
    }

    @Test
    void canonicalRequestLosesOnlyTheSessionTokenValue() {
        String canonical = "POST\n/\n\ncontent-type:application/x-www-form-urlencoded; charset=utf-8\n"
                + "host:sts.us-east-1.amazonaws.com\nx-amz-date:20261205T112340Z\n"
                + "x-amz-security-token:IQoJb3JpZ2luX2VjEXAMPLE\n\n"
                + "content-type;host;x-amz-date;x-amz-security-token\nc42529173803cf3edd9c";

        assertThat(WifRedaction.canonicalRequest(canonical)).isEqualTo(
                canonical.replace("IQoJb3JpZ2luX2VjEXAMPLE", "<redacted>"));
    }

    @Test
    void jwtKeepsHeaderAndPayloadButOnlyTheConfiguredSignatureCharacters() {
        String out = WifRedaction.token(JWT, 8);

        assertThat(out).isEqualTo("eyJhbGciOiJFUzM4NCJ9.eyJzdWIiOiJ4In0.abcdefgh…");
        assertThat(out).doesNotContain("ijklmnop");
        assertThat(WifRedaction.token(JWT, 20)).endsWith(".abcdefghijklmnopqrst…");
        assertThat(WifRedaction.token(JWT, 0)).endsWith("…").doesNotContain("abc");
    }

    @Test
    void fullKeepsTheWholeToken() {
        assertThat(WifRedaction.token(JWT, WifRedaction.FULL)).isEqualTo(JWT);
        assertThat(WifRedaction.text("<t>" + JWT + "</t>", WifRedaction.FULL)).isEqualTo("<t>" + JWT + "</t>");
    }

    @Test
    void signatureCharsSettingIsFullByDefaultOrANumber() {
        assertThat(WifRedaction.parseSignatureChars(null)).isEqualTo(WifRedaction.FULL);
        assertThat(WifRedaction.parseSignatureChars("")).isEqualTo(WifRedaction.FULL);
        assertThat(WifRedaction.parseSignatureChars("full")).isEqualTo(WifRedaction.FULL);
        assertThat(WifRedaction.parseSignatureChars(" FULL ")).isEqualTo(WifRedaction.FULL);
        assertThat(WifRedaction.parseSignatureChars("16")).isEqualTo(16);
        assertThat(WifRedaction.parseSignatureChars("0")).isEqualTo(0);
        assertThat(WifRedaction.parseSignatureChars("-5")).isEqualTo(0);
        // a value that is not understood falls back to the safe direction: cut
        assertThat(WifRedaction.parseSignatureChars("all of it")).isEqualTo(WifRedaction.FALLBACK_CHARS);
    }

    @Test
    void everyJwtInATextIsShortened() {
        String xml = "<WebIdentityToken>" + JWT + "</WebIdentityToken><Other>" + JWT + "</Other>";

        String out = WifRedaction.text(xml, 8);

        assertThat(out).isEqualTo("<WebIdentityToken>eyJhbGciOiJFUzM4NCJ9.eyJzdWIiOiJ4In0.abcdefgh…</WebIdentityToken>"
                + "<Other>eyJhbGciOiJFUzM4NCJ9.eyJzdWIiOiJ4In0.abcdefgh…</Other>");
    }

    @Test
    void textWithoutJwtIsUnchanged() {
        String error = "<ErrorResponse><Error><Code>AccessDenied</Code><Message>not authorized</Message></Error></ErrorResponse>";
        assertThat(WifRedaction.text(error, 8)).isEqualTo(error);
    }

    @Test
    void shortSignaturesAreLeftAlone() {
        assertThat(WifRedaction.token("eyJhIjoxfQ.eyJiIjoyfQ.abc", 8)).isEqualTo("eyJhIjoxfQ.eyJiIjoyfQ.abc");
    }
}
