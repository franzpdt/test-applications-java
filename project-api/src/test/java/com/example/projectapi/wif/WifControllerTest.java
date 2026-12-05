package com.example.projectapi.wif;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import net.logstash.logback.encoder.LogstashEncoder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Map;

import static com.example.projectapi.wif.WifTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

/** The real Spring app with the validating endpoint switched on (WIF_ISSUER set). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WifControllerTest {

    private static final KeyPair EC = ecKeyPair();
    private static final Issuer ISSUER;

    static {
        try {
            ISSUER = new Issuer();
            ISSUER.jwks = jwks(Map.of("EC384_0", EC.getPublic()));
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("WIF_ISSUER", () -> ISSUER.url);
        registry.add("WIF_AUDIENCE", () -> AUDIENCE);
        registry.add("WIF_EXPECTED_ACCOUNT", () -> ACCOUNT);
        registry.add("WIF_EXPECTED_FUNCTION_ARN", () -> FUNCTION_ARN);
        registry.add("WIF_EXPECTED_TENANT", () -> "tenant-a");
        registry.add("WIF_EXPECTED_APP", () -> "project-api-wif");
    }

    @AfterAll
    static void stopIssuer() {
        ISSUER.close();
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private Logger wifLogger;
    private ListAppender<ILoggingEvent> appender;
    private LogstashEncoder encoder;

    @BeforeEach
    void captureLog() {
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
    void releaseLog() {
        wifLogger.detachAppender(appender);
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String validToken() {
        return mint("ES384", "EC384_0", EC.getPrivate(), payload(ISSUER.url, Instant.now().getEpochSecond()));
    }

    /** HTTP header names are case-insensitive: the log keeps them as the client sent them. */
    private static String header(JsonNode headers, String name) {
        java.util.Iterator<String> names = headers.fieldNames();
        while (names.hasNext()) {
            String candidate = names.next();
            if (candidate.equalsIgnoreCase(name)) {
                return headers.get(candidate).asText();
            }
        }
        return null;
    }

    @Test
    void noTokenIsAnUnauthorizedWithAChallengeAndTheChecksSoFar() throws Exception {
        HttpResponse<String> response = get("/api/wif/whoami");

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.get("valid").asBoolean()).isFalse();
        assertThat(body.get("reason").asText()).isEqualTo("header.authorization");
        assertThat(body.get("checks").get(0).get("result").asText()).isEqualTo("fail");
        assertThat(body.get("checks")).as("always all checks").hasSize(17);
        assertThat(body.get("failed").toString()).isEqualTo("[\"header.authorization\"]");
    }

    @Test
    void validTokenIsAcceptedAndTheIdentityIsReturned() throws Exception {
        HttpResponse<String> response = get("/api/wif/whoami", "Authorization", "Bearer " + validToken());

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.get("valid").asBoolean()).isTrue();
        assertThat(body.get("identity").get("aws_account").asText()).isEqualTo(ACCOUNT);
        assertThat(body.get("identity").get("lambda_source_function_arn").asText()).isEqualTo(FUNCTION_ARN);
        assertThat(body.get("identity").get("seconds_remaining").asLong()).isBetween(110L, 120L);
        assertThat(body.get("checks")).hasSize(17);
    }

    @Test
    void aTamperedTokenIsRejectedWithInvalidToken() throws Exception {
        HttpResponse<String> response = get("/api/wif/whoami", "Authorization",
                "Bearer " + tamperSignature(validToken()));

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer error=\"invalid_token\"");
        JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.get("reason").asText()).isEqualTo("jwt.signature");
        assertThat(body.get("checks")).hasSize(17);
        assertThat(body.get("failed").toString()).isEqualTo("[\"jwt.signature\"]");
    }

    @Test
    void theExistingRoutesAreUnchanged() throws Exception {
        HttpResponse<String> response = get("/api/projects");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("Phoenix");
    }

    @Test
    void theIncomingRequestIsLoggedWithAllHeaders() throws Exception {
        String token = validToken();
        get("/api/wif/whoami", "Authorization", "Bearer " + token,
                "traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01",
                "x-custom-trace", "custom-trace-value;123");

        JsonNode received = null;
        for (ILoggingEvent event : appender.list) {
            JsonNode line = MAPPER.readTree(encoder.encode(event));
            if (line.get("wif.stage").asText().equals("ec2.received")) {
                received = line;
            }
        }
        assertThat(received).isNotNull();
        assertThat(received.get("url.path").asText()).isEqualTo("/api/wif/whoami");
        assertThat(received.get("client.address").asText()).isIn("127.0.0.1", "0:0:0:0:0:0:0:1");
        JsonNode headers = received.get("http.request.headers");
        assertThat(header(headers, "traceparent")).startsWith("00-0af7651916cd43dd");
        assertThat(header(headers, "x-custom-trace")).startsWith("custom-trace-value");
        assertThat(header(headers, "authorization")).isEqualTo("Bearer " + token);
        assertThat(received.get("wif.token_present").asBoolean()).isTrue();
    }
}
