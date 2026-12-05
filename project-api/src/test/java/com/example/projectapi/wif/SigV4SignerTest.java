package com.example.projectapi.wif;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Checks the signer against the examples AWS publishes for SigV4. */
class SigV4SignerTest {

    private static final SigV4Signer.Credentials EXAMPLE = new SigV4Signer.Credentials(
            "AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY", null);
    private static final Instant TIME = Instant.parse("2015-08-30T12:36:00Z");

    /** AWS SigV4 test suite, case "get-vanilla". */
    @Test
    void getVanilla() {
        SigV4Signer.SignedRequest signed = SigV4Signer.sign("GET", URI.create("https://example.amazonaws.com/"),
                Map.of(), new byte[0], "us-east-1", "service", EXAMPLE, TIME);

        assertThat(signed.canonicalRequest()).isEqualTo("""
                GET
                /

                host:example.amazonaws.com
                x-amz-date:20150830T123600Z

                host;x-amz-date
                e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855""");
        assertThat(signed.signature()).isEqualTo("5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31");
        assertThat(signed.headers().get("authorization")).isEqualTo(
                "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, "
                        + "SignedHeaders=host;x-amz-date, "
                        + "Signature=5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31");
    }

    /** IAM user guide example: GET ?Action=ListUsers&Version=2010-05-08 with a content-type header. */
    @Test
    void iamListUsersExample() {
        SigV4Signer.SignedRequest signed = SigV4Signer.sign("GET",
                URI.create("https://iam.amazonaws.com/?Action=ListUsers&Version=2010-05-08"),
                Map.of("Content-Type", "application/x-www-form-urlencoded; charset=utf-8"),
                new byte[0], "us-east-1", "iam", EXAMPLE, TIME);

        assertThat(signed.stringToSign()).isEqualTo("""
                AWS4-HMAC-SHA256
                20150830T123600Z
                20150830/us-east-1/iam/aws4_request
                f536975d06c0309214f805bb90ccff089219ecd68b2577efef23edd43b7e1a59""");
        assertThat(signed.signature()).isEqualTo("5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7");
    }

    @Test
    void sessionTokenIsSigned() {
        SigV4Signer.SignedRequest signed = SigV4Signer.sign("POST", URI.create("https://sts.us-east-1.amazonaws.com/"),
                Map.of("content-type", "application/x-www-form-urlencoded; charset=utf-8"),
                "Action=GetWebIdentityToken".getBytes(StandardCharsets.UTF_8), "us-east-1", "sts",
                new SigV4Signer.Credentials("AKIDEXAMPLE", "secret", "TOKEN"), TIME);

        assertThat(signed.headers()).containsEntry("x-amz-security-token", "TOKEN");
        assertThat(signed.headers().get("authorization"))
                .contains("SignedHeaders=content-type;host;x-amz-date;x-amz-security-token");
        assertThat(signed.credentialScope()).isEqualTo("20150830/us-east-1/sts/aws4_request");
    }

    @Test
    void uriEncodeKeepsUnreservedOnly() {
        assertThat(SigV4Signer.uriEncode("example:tenant-a")).isEqualTo("example%3Atenant-a");
        assertThat(SigV4Signer.uriEncode("https://a.b/c d~_-.")).isEqualTo("https%3A%2F%2Fa.b%2Fc%20d~_-.");
    }
}
