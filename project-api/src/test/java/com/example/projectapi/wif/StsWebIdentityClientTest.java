package com.example.projectapi.wif;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.w3c.dom.Document;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.function.UnaryOperator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StsWebIdentityClientTest {

    @Test
    void formBodyEncodesAudiencesAndTags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("tenant", "tenant-a");
        tags.put("app", "project-api-wif");
        StsWebIdentityClient.TokenRequest request = new StsWebIdentityClient.TokenRequest(
                List.of("example:tenant-a", "https://tenant-a.example.com"), 120, "ES384", tags);

        assertThat(StsWebIdentityClient.formBody(request)).isEqualTo(
                "Action=GetWebIdentityToken&Version=2011-06-15"
                        + "&Audience.member.1=example%3Atenant-a"
                        + "&Audience.member.2=https%3A%2F%2Ftenant-a.example.com"
                        + "&DurationSeconds=120&SigningAlgorithm=ES384"
                        + "&Tags.member.1.Key=tenant&Tags.member.1.Value=tenant-a"
                        + "&Tags.member.2.Key=app&Tags.member.2.Value=project-api-wif");
    }

    @Test
    void parsesErrorResponse() throws Exception {
        Document xml = StsWebIdentityClient.parseXml("""
                <ErrorResponse xmlns="https://sts.amazonaws.com/doc/2011-06-15/">
                  <Error><Type>Sender</Type><Code>AccessDenied</Code><Message>not authorized</Message></Error>
                  <RequestId>abc</RequestId>
                </ErrorResponse>""");

        assertThat(StsWebIdentityClient.text(xml, "Code", null)).isEqualTo("AccessDenied");
        assertThat(StsWebIdentityClient.text(xml, "Message", null)).isEqualTo("not authorized");
        assertThat(StsWebIdentityClient.text(xml, "WebIdentityToken", "none")).isEqualTo("none");
    }

    @Test
    void rejectsDoctype() {
        assertThatThrownBy(() -> StsWebIdentityClient.parseXml(
                "<?xml version=\"1.0\"?><!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><x>&e;</x>"))
                .isInstanceOf(Exception.class);
    }

    /**
     * Real call to STS with the credentials in the environment, using the full planned parameter
     * set (2 audiences, 120 s, request tags). Run with:
     * <pre>
     * eval "$(aws configure export-credentials --format env)"
     * WIF_LIVE_TEST=true [WIF_LIVE_ALG=RS256] [WIF_CAPTURE_DIR=/dir] \
     *   ./gradlew test --tests '*StsWebIdentityClientTest.liveCall' --rerun-tasks
     * </pre>
     * The account must have outbound identity federation enabled. With {@code WIF_CAPTURE_DIR} the
     * complete exchange is written to that directory (session token, access key ID and request
     * signature redacted; the response token is kept in full and expires after 120 s).
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "WIF_LIVE_TEST", matches = "true")
    void liveCall() throws Exception {
        String alg = System.getenv().getOrDefault("WIF_LIVE_ALG", "ES384");
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("tenant", "tenant-a");
        tags.put("app", "project-api-wif");
        StsWebIdentityClient.TokenResult result = StsWebIdentityClient.fromEnvironment().getWebIdentityToken(
                new StsWebIdentityClient.TokenRequest(
                        List.of("example:tenant-a", "https://tenant-a.example.com"), 120, alg, tags));

        assertThat(result.exchange().status()).isEqualTo(200);
        assertThat(result.token().split("\\.")).hasSize(3);
        assertThat(result.expiration()).isAfter(Instant.now());

        String dir = System.getenv("WIF_CAPTURE_DIR");
        if (dir != null) {
            writeCapture(Path.of(dir), result);
        }
    }

    private static void writeCapture(Path dir, StsWebIdentityClient.TokenResult result) throws Exception {
        StsWebIdentityClient.Exchange x = result.exchange();
        String sessionToken = System.getenv("AWS_SESSION_TOKEN");
        String accessKeyId = System.getenv("AWS_ACCESS_KEY_ID");
        UnaryOperator<String> redact = text -> {
            String out = text;
            if (sessionToken != null && !sessionToken.isEmpty()) {
                out = out.replace(sessionToken, "<redacted>");
            }
            return out.replace(accessKeyId, "<redacted>")
                    .replaceAll("Signature=[0-9a-f]+", "Signature=<redacted>");
        };
        Files.createDirectories(dir);

        StringBuilder request = new StringBuilder(x.method() + " " + URI.create(x.url()).getPath() + " HTTP/1.1\n");
        x.requestHeaders().forEach((name, value) -> request.append(name).append(": ").append(value).append('\n'));
        request.append('\n').append(x.requestBody()).append('\n');
        Files.writeString(dir.resolve("request.http"), redact.apply(request.toString()));

        Files.writeString(dir.resolve("signing.txt"), redact.apply("CanonicalRequest:\n" + x.canonicalRequest()
                + "\n\nStringToSign:\n" + x.stringToSign() + "\n"));

        StringBuilder response = new StringBuilder("HTTP/1.1 " + x.status() + "  (" + x.durationMillis() + " ms)\n");
        new java.util.TreeMap<>(x.responseHeaders())
                .forEach((name, values) -> response.append(name).append(": ").append(String.join(", ", values)).append('\n'));
        response.append('\n').append(x.responseBody()).append('\n');
        Files.writeString(dir.resolve("response.http"), response.toString());

        String[] parts = result.token().split("\\.");
        Base64.Decoder decoder = Base64.getUrlDecoder();
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        Files.writeString(dir.resolve("token.jwt"), result.token() + "\n");
        Files.writeString(dir.resolve("token.header.json"),
                mapper.writeValueAsString(mapper.readTree(decoder.decode(parts[0]))) + "\n");
        Files.writeString(dir.resolve("token.payload.json"),
                mapper.writeValueAsString(mapper.readTree(decoder.decode(parts[1]))) + "\n");
    }
}
