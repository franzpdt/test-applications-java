package com.example.projectapi.wif;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs the real client against a local HTTP server and checks the JSON log lines it produces. */
class WifLogTest {

    private static final String SESSION_TOKEN = "IQoJb3JpZ2luX2VjEXAMPLESESSIONTOKEN";
    private static final String ACCESS_KEY_ID = "ASIAEXAMPLEKEYID123";
    private static final String SECRET = "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY";
    private static final String SIGNATURE = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer server;
    private Logger wifLogger;
    private ListAppender<ILoggingEvent> appender;
    private LogstashEncoder encoder;

    @BeforeEach
    void setUp() {
        wifLogger = (Logger) LoggerFactory.getLogger("wif");
        wifLogger.setLevel(Level.INFO);
        appender = new ListAppender<>();
        appender.start();
        wifLogger.addAppender(appender);
        encoder = new LogstashEncoder();
        encoder.setContext(wifLogger.getLoggerContext());
        encoder.start();
    }

    @AfterEach
    void tearDown() {
        wifLogger.detachAppender(appender);
        if (server != null) {
            server.stop(0);
        }
    }

    private static String b64(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static String fakeJwt() {
        return b64("{\"kid\":\"EC384_0\",\"typ\":\"JWT\",\"alg\":\"ES384\"}") + "."
                + b64("{\"aud\":[\"example:tenant-a\"],\"sub\":\"arn:aws:iam::123456789012:role/test\","
                + "\"iss\":\"https://x.tokens.sts.global.api.aws\",\"exp\":2000000120,\"iat\":2000000000}")
                + "." + SIGNATURE;
    }

    private StsWebIdentityClient clientAnswering(int status, String body) throws Exception {
        return clientAnswering(status, body, new WifLog(8));
    }

    private StsWebIdentityClient clientAnswering(int status, String body, WifLog wifLog) throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml");
            exchange.getResponseHeaders().add("x-amzn-RequestId", "req-123");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return new StsWebIdentityClient(URI.create("http://localhost:" + server.getAddress().getPort() + "/"),
                "us-east-1", new SigV4Signer.Credentials(ACCESS_KEY_ID, SECRET, SESSION_TOKEN),
                HttpClient.newHttpClient(), Clock.fixed(Instant.parse("2026-12-05T11:23:40Z"), ZoneOffset.UTC),
                wifLog);
    }

    private static StsWebIdentityClient.TokenRequest request() {
        return new StsWebIdentityClient.TokenRequest(List.of("example:tenant-a"), 120, "ES384",
                Map.of("tenant", "tenant-a"));
    }

    private JsonNode json(int index) throws Exception {
        return MAPPER.readTree(encoder.encode(appender.list.get(index)));
    }

    @Test
    void successLogsRedactedRequestAndResponseWithDecodedToken() throws Exception {
        String jwt = fakeJwt();
        StsWebIdentityClient client = clientAnswering(200, "<GetWebIdentityTokenResponse "
                + "xmlns=\"https://sts.amazonaws.com/doc/2011-06-15/\"><GetWebIdentityTokenResult>"
                + "<WebIdentityToken>" + jwt + "</WebIdentityToken><Expiration>2033-05-18T03:35:20Z</Expiration>"
                + "</GetWebIdentityTokenResult></GetWebIdentityTokenResponse>");

        client.getWebIdentityToken(request());

        assertThat(appender.list).hasSize(2);

        JsonNode req = json(0);
        assertThat(req.get("wif.stage").asText()).isEqualTo("sts.request");
        assertThat(req.get("http.request.method").asText()).isEqualTo("POST");
        assertThat(req.get("http.url").asText()).startsWith("http://localhost:");
        JsonNode headers = req.get("http.request.headers");
        assertThat(headers.get("x-amz-security-token").asText()).isEqualTo("<redacted>");
        assertThat(headers.get("authorization").asText())
                .contains("Credential=<redacted>/20261205/us-east-1/sts/aws4_request")
                .contains("SignedHeaders=content-type;host;x-amz-date;x-amz-security-token")
                .contains("Signature=<redacted>");
        assertThat(headers.get("x-amz-date").asText()).isEqualTo("20261205T112340Z");
        assertThat(req.get("http.request.body").asText())
                .startsWith("Action=GetWebIdentityToken&Version=2011-06-15&Audience.member.1=example%3Atenant-a")
                .contains("DurationSeconds=120").contains("SigningAlgorithm=ES384")
                .contains("Tags.member.1.Key=tenant");
        assertThat(req.get("sigv4.canonical_request").asText()).contains("x-amz-security-token:<redacted>");
        assertThat(req.get("sigv4.string_to_sign").asText()).startsWith("AWS4-HMAC-SHA256\n20261205T112340Z\n");

        JsonNode res = json(1);
        assertThat(res.get("wif.stage").asText()).isEqualTo("sts.response");
        assertThat(res.get("http.response.status_code").asInt()).isEqualTo(200);
        assertThat(res.get("http.response.headers").get("x-amzn-requestid").asText()).isEqualTo("req-123");
        assertThat(res.get("http.response.body").asText())
                .contains(jwt.substring(0, jwt.lastIndexOf('.') + 1) + "abcdefgh…")
                .doesNotContain(SIGNATURE);
        assertThat(res.get("token.header").get("alg").asText()).isEqualTo("ES384");
        assertThat(res.get("token.header").get("kid").asText()).isEqualTo("EC384_0");
        assertThat(res.get("token.claims").get("aud").get(0).asText()).isEqualTo("example:tenant-a");
        assertThat(res.get("token.claims").get("exp").asLong()).isEqualTo(2000000120L);
        assertThat(res.get("message").asText()).endsWith("abcdefgh…");

        // Nothing secret anywhere in either line (all fields, message and stack traces included).
        for (int i = 0; i < 2; i++) {
            String line = new String(encoder.encode(appender.list.get(i)), StandardCharsets.UTF_8);
            assertThat(line).doesNotContain(SESSION_TOKEN).doesNotContain(ACCESS_KEY_ID)
                    .doesNotContain(SECRET).doesNotContain(SIGNATURE);
            assertThat(line).doesNotContainPattern("Signature=[0-9a-f]{16,}");
        }
    }

    @Test
    void fullTokenIsLoggedWhenConfiguredButCredentialsStayRedacted() throws Exception {
        String jwt = fakeJwt();
        StsWebIdentityClient client = clientAnswering(200, "<r><WebIdentityToken>" + jwt + "</WebIdentityToken></r>",
                new WifLog(WifRedaction.FULL));

        client.getWebIdentityToken(request());

        JsonNode res = json(1);
        assertThat(res.get("message").asText()).endsWith(jwt);
        assertThat(res.get("http.response.body").asText()).contains(jwt);
        assertThat(res.get("token.claims").get("aud").get(0).asText()).isEqualTo("example:tenant-a");
        for (int i = 0; i < 2; i++) {
            String line = new String(encoder.encode(appender.list.get(i)), StandardCharsets.UTF_8);
            assertThat(line).doesNotContain(SESSION_TOKEN).doesNotContain(ACCESS_KEY_ID).doesNotContain(SECRET);
            assertThat(line).doesNotContainPattern("Signature=[0-9a-f]{16,}");
        }
        assertThat(json(0).get("http.request.headers").get("authorization").asText()).contains("Signature=<redacted>");
    }

    @Test
    void stsErrorIsLoggedAsWarningWithCodeAndMessage() throws Exception {
        StsWebIdentityClient client = clientAnswering(403, "<ErrorResponse xmlns=\"https://sts.amazonaws.com/doc/2011-06-15/\">"
                + "<Error><Type>Sender</Type><Code>AccessDenied</Code><Message>User is not authorized to perform "
                + "sts:GetWebIdentityToken</Message></Error><RequestId>req-123</RequestId></ErrorResponse>");

        assertThatThrownBy(() -> client.getWebIdentityToken(request()))
                .isInstanceOf(StsWebIdentityClient.StsException.class)
                .hasMessageContaining("AccessDenied");

        assertThat(appender.list).hasSize(2);
        assertThat(appender.list.get(0).getLevel()).isEqualTo(Level.INFO);
        assertThat(appender.list.get(1).getLevel()).isEqualTo(Level.WARN);
        JsonNode res = json(1);
        assertThat(res.get("wif.stage").asText()).isEqualTo("sts.response");
        assertThat(res.get("http.response.status_code").asInt()).isEqualTo(403);
        assertThat(res.get("sts.error.code").asText()).isEqualTo("AccessDenied");
        assertThat(res.get("sts.error.message").asText()).contains("sts:GetWebIdentityToken");
        assertThat(res.has("token.claims")).isFalse();
        assertThat(res.get("http.response.body").asText()).contains("<Code>AccessDenied</Code>");
    }

    @Test
    void unparsableResponseIsStillLogged() throws Exception {
        StsWebIdentityClient client = clientAnswering(502, "<html>Bad gateway");

        assertThatThrownBy(() -> client.getWebIdentityToken(request())).isInstanceOf(Exception.class);

        assertThat(appender.list).hasSize(2);
        JsonNode res = json(1);
        assertThat(res.get("http.response.status_code").asInt()).isEqualTo(502);
        assertThat(res.get("sts.error.code").asText()).isEqualTo("UnparsableResponse");
        assertThat(res.get("http.response.body").asText()).isEqualTo("<html>Bad gateway");
    }

    @Test
    void clientWithoutLoggerStaysSilent() throws Exception {
        StsWebIdentityClient client = clientAnswering(200, "<r><WebIdentityToken>" + fakeJwt() + "</WebIdentityToken></r>");
        StsWebIdentityClient quiet = new StsWebIdentityClient(
                URI.create("http://localhost:" + server.getAddress().getPort() + "/"), "us-east-1",
                new SigV4Signer.Credentials(ACCESS_KEY_ID, SECRET, SESSION_TOKEN), HttpClient.newHttpClient(),
                Clock.systemUTC(), null);

        quiet.getWebIdentityToken(request());

        assertThat(appender.list).isEmpty();
        assertThat(client).isNotNull();
    }
}
