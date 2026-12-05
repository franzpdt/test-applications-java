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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Runs the whole flow against local stand-ins for AWS STS and for the target service. */
class WifCallerTest {

    private static final String SIGNATURE = "abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final Instant NOW = Instant.parse("2033-05-18T03:33:20Z"); // epoch 2000000000
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HttpServer stsServer;
    private HttpServer targetServer;
    private final AtomicReference<String> stsRequestBody = new AtomicReference<>();
    private final AtomicInteger stsCalls = new AtomicInteger();
    private final AtomicReference<String> targetAuthorization = new AtomicReference<>();
    private final AtomicInteger targetCalls = new AtomicInteger();
    private final List<Long> sleeps = new ArrayList<>();

    private Logger wifLogger;
    private ListAppender<ILoggingEvent> appender;
    private LogstashEncoder encoder;
    private final String jwt = fakeJwt();

    @BeforeEach
    void setUp() throws Exception {
        ColdPathTiming.claimFirstCall(); // the cold-path probe is tested on its own (coldCallIsTimedAndProbedOnce)
        wifLogger = (Logger) LoggerFactory.getLogger("wif");
        wifLogger.setLevel(Level.INFO);
        appender = new ListAppender<>();
        appender.start();
        wifLogger.addAppender(appender);
        encoder = new LogstashEncoder();
        encoder.setContext(wifLogger.getLoggerContext());
        encoder.start();

        stsServer = serve(200, "<GetWebIdentityTokenResponse xmlns=\"https://sts.amazonaws.com/doc/2011-06-15/\">"
                + "<GetWebIdentityTokenResult><WebIdentityToken>" + jwt + "</WebIdentityToken>"
                + "<Expiration>2033-05-18T03:35:20Z</Expiration></GetWebIdentityTokenResult>"
                + "</GetWebIdentityTokenResponse>", stsRequestBody, stsCalls, null);
        targetServer = serve(200, "{\"valid\":true}", null, targetCalls, targetAuthorization);
    }

    @AfterEach
    void tearDown() {
        wifLogger.detachAppender(appender);
        stsServer.stop(0);
        targetServer.stop(0);
    }

    private HttpServer serve(int status, String responseBody, AtomicReference<String> bodyCapture,
                             AtomicInteger counter, AtomicReference<String> authorizationCapture) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            counter.incrementAndGet();
            if (bodyCapture != null) {
                bodyCapture.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            }
            if (authorizationCapture != null) {
                authorizationCapture.set(exchange.getRequestHeaders().getFirst("Authorization"));
            }
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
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

    private WifCaller caller(String targetUrl, StsWebIdentityClient sts, int signatureChars) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("tenant", "tenant-a");
        tags.put("app", "project-api-wif");
        WifConfig config = new WifConfig(targetUrl, List.of("example:tenant-a", "https://tenant-a.example.com"),
                120, tags, "ES384");
        return new WifCaller(config, sts, HttpClient.newHttpClient(), new WifLog(signatureChars),
                Clock.fixed(NOW, ZoneOffset.UTC), sleeps::add, signatureChars);
    }

    private StsWebIdentityClient stsClient(int signatureChars) {
        return new StsWebIdentityClient(URI.create("http://localhost:" + stsServer.getAddress().getPort() + "/"),
                "us-east-1", new SigV4Signer.Credentials("AKIDEXAMPLE", "secret", "SESSION"),
                HttpClient.newHttpClient(), Clock.fixed(NOW, ZoneOffset.UTC), new WifLog(signatureChars));
    }

    private WifCaller caller(int signatureChars) {
        return caller("http://localhost:" + targetServer.getAddress().getPort(), stsClient(signatureChars), signatureChars);
    }

    private JsonNode logLine(int index) throws Exception {
        return MAPPER.readTree(encoder.encode(appender.list.get(index)));
    }

    private static JsonNode json(Object body) {
        return MAPPER.valueToTree(body);
    }

    @Test
    void okSendsTheValidTokenAndReportsTheTargetsAnswer() throws Exception {
        WifCaller.Result result = caller(8).call("ok", null);

        assertThat(result.status()).isEqualTo(200);
        JsonNode body = json(result.body());
        assertThat(body.get("case").asText()).isEqualTo("ok");
        assertThat(body.get("result").asText()).isEqualTo("ok");
        assertThat(body.get("algorithm").asText()).isEqualTo("ES384");
        assertThat(body.get("target").get("status").asInt()).isEqualTo(200);
        assertThat(body.get("target").get("body").get("valid").asBoolean()).isTrue();
        assertThat(body.get("token").get("header").get("kid").asText()).isEqualTo("EC384_0");
        assertThat(body.get("token").get("claims").get("aud").get(0).asText()).isEqualTo("example:tenant-a");
        assertThat(body.get("token").get("jwt").asText()).endsWith(".abcdefgh…");

        // what STS received
        assertThat(stsRequestBody.get())
                .contains("Audience.member.1=example%3Atenant-a")
                .contains("Audience.member.2=https%3A%2F%2Ftenant-a.example.com")
                .contains("DurationSeconds=120").contains("SigningAlgorithm=ES384")
                .contains("Tags.member.1.Key=tenant&Tags.member.1.Value=tenant-a")
                .contains("Tags.member.2.Key=app&Tags.member.2.Value=project-api-wif");
        // what the target received: the real, complete token
        assertThat(targetAuthorization.get()).isEqualTo("Bearer " + jwt);

        // the four log stages in order
        List<String> stages = new ArrayList<>();
        for (int i = 0; i < appender.list.size(); i++) {
            stages.add(logLine(i).get("wif.stage").asText());
        }
        assertThat(stages).containsExactly("sts.request", "sts.response", "ec2.request", "ec2.response");
        JsonNode ec2Request = logLine(2);
        assertThat(ec2Request.get("wif.case").asText()).isEqualTo("ok");
        assertThat(ec2Request.get("wif.token_sent").asBoolean()).isTrue();
        assertThat(ec2Request.get("http.url").asText()).endsWith("/api/wif/whoami");
        assertThat(ec2Request.get("http.request.headers").get("Authorization").asText())
                .startsWith("Bearer eyJ").endsWith(".abcdefgh…").doesNotContain(SIGNATURE);
        assertThat(logLine(3).get("http.response.status_code").asInt()).isEqualTo(200);
        assertThat(logLine(3).get("http.response.body").asText()).isEqualTo("{\"valid\":true}");
    }

    @Test
    void fullTokenSettingLogsAndReturnsTheCompleteToken() throws Exception {
        WifCaller.Result result = caller(WifRedaction.FULL).call("ok", null);

        assertThat(json(result.body()).get("token").get("jwt").asText()).isEqualTo(jwt);
        assertThat(logLine(2).get("http.request.headers").get("Authorization").asText()).isEqualTo("Bearer " + jwt);
    }

    @Test
    void noneSendsNoAuthorizationHeaderAndRequestsNoToken() throws Exception {
        targetServer.stop(0);
        targetServer = serve(401, "{\"error\":\"missing bearer token\"}", null, targetCalls, targetAuthorization);

        WifCaller.Result result = caller(8).call("none", null);

        assertThat(stsCalls.get()).isZero();
        assertThat(targetAuthorization.get()).isNull();
        assertThat(result.status()).isEqualTo(200);
        JsonNode body = json(result.body());
        assertThat(body.get("result").asText()).isEqualTo("rejected-by-target");
        assertThat(body.get("target").get("status").asInt()).isEqualTo(401);
        assertThat(body.get("token").isNull()).isTrue();
        assertThat(appender.list).hasSize(2);
        assertThat(logLine(0).get("wif.stage").asText()).isEqualTo("ec2.request");
        assertThat(logLine(0).get("wif.token_sent").asBoolean()).isFalse();
        assertThat(logLine(0).get("http.request.headers").has("Authorization")).isFalse();
        assertThat(appender.list.get(1).getLevel()).isEqualTo(Level.WARN);
    }

    @Test
    void tamperedChangesOnlyTheSignature() throws Exception {
        WifCaller.Result result = caller(8).call("tampered", null);

        String sent = targetAuthorization.get().substring("Bearer ".length());
        assertThat(sent).isNotEqualTo(jwt);
        assertThat(sent.substring(0, sent.lastIndexOf('.'))).isEqualTo(jwt.substring(0, jwt.lastIndexOf('.')));
        assertThat(sent.substring(sent.lastIndexOf('.') + 1)).hasSameSizeAs(SIGNATURE)
                .isNotEqualTo(SIGNATURE).endsWith(SIGNATURE.substring(1));
        assertThat(json(result.body()).get("token").get("tampered").asText()).contains("signature");
    }

    @Test
    void expiredAsksForTheShortestTokenAndSendsItOnlyAfterItExpired() throws Exception {
        WifCaller.Result result = caller(8).call("expired", null);

        assertThat(stsRequestBody.get()).contains("DurationSeconds=60");
        // token expires at epoch 2000000120, "now" is epoch 2000000000: wait 120 s + 5 s margin
        assertThat(sleeps).containsExactly(125_000L);
        assertThat(targetAuthorization.get()).isEqualTo("Bearer " + jwt);
        assertThat(json(result.body()).get("token").get("waitedSeconds").asLong()).isEqualTo(125);
    }

    @Test
    void wrongAudienceRequestsADifferentSingleAudience() throws Exception {
        caller(8).call("wrong-aud", null);

        assertThat(stsRequestBody.get()).contains("Audience.member.1=example%3Aother")
                .doesNotContain("Audience.member.2").doesNotContain("tenant-a.example.com");
    }

    @Test
    void longDurationRequestsFifteenMinutes() throws Exception {
        caller(8).call("long-duration", null);

        assertThat(stsRequestBody.get()).contains("DurationSeconds=900");
    }

    @Test
    void wrongTagChangesOnlyTheTenantTag() throws Exception {
        caller(8).call("wrong-tag", null);

        assertThat(stsRequestBody.get()).contains("Tags.member.1.Key=tenant&Tags.member.1.Value=other")
                .contains("Tags.member.2.Key=app&Tags.member.2.Value=project-api-wif");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ES384", "RS256"})
    void algorithmParameterSelectsTheSigningAlgorithm(String alg) throws Exception {
        caller(8).call("ok", alg);

        assertThat(stsRequestBody.get()).contains("SigningAlgorithm=" + alg);
    }

    @Test
    void unknownCaseOrAlgorithmIsRejectedBeforeAnyCall() throws Exception {
        WifCaller.Result badCase = caller(8).call("steal", null);
        WifCaller.Result badAlg = caller(8).call("ok", "HS256");

        assertThat(badCase.status()).isEqualTo(400);
        assertThat(json(badCase.body()).get("allowed cases").toString()).contains("tampered").contains("wrong-tag");
        assertThat(badAlg.status()).isEqualTo(400);
        assertThat(json(badAlg.body()).get("allowed algorithms").toString()).contains("ES384").contains("RS256");
        assertThat(stsCalls.get()).isZero();
        assertThat(targetCalls.get()).isZero();
    }

    @Test
    void stsRefusalIsReportedAndTheTargetIsNeverCalled() throws Exception {
        stsServer.stop(0);
        stsServer = serve(403, "<ErrorResponse xmlns=\"https://sts.amazonaws.com/doc/2011-06-15/\"><Error>"
                + "<Type>Sender</Type><Code>AccessDenied</Code><Message>not authorized to perform "
                + "sts:GetWebIdentityToken</Message></Error><RequestId>r</RequestId></ErrorResponse>",
                stsRequestBody, stsCalls, null);

        WifCaller.Result result = caller(8).call("wrong-aud", null);

        assertThat(result.status()).isEqualTo(403);
        JsonNode body = json(result.body());
        assertThat(body.get("result").asText()).isEqualTo("sts-denied");
        assertThat(body.get("sts").get("code").asText()).isEqualTo("AccessDenied");
        assertThat(body.get("sts").get("httpStatus").asInt()).isEqualTo(403);
        assertThat(body.get("request").get("audiences").get(0).asText()).isEqualTo("example:other");
        assertThat(targetCalls.get()).isZero();
    }

    @Test
    void unreachableTargetGivesBadGatewayAndALogLine() throws Exception {
        int closedPort;
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        WifCaller caller = caller("http://localhost:" + closedPort, stsClient(8), 8);

        WifCaller.Result result = caller.call("ok", null);

        assertThat(result.status()).isEqualTo(502);
        assertThat(json(result.body()).get("result").asText()).isEqualTo("target-unreachable");
        JsonNode last = logLine(appender.list.size() - 1);
        assertThat(last.get("wif.stage").asText()).isEqualTo("ec2.response");
        assertThat(last.get("error.type").asText()).isNotBlank();
        assertThat(appender.list.get(appender.list.size() - 1).getLevel()).isEqualTo(Level.WARN);
    }

    @Test
    void coldCallIsTimedAndProbedOnce() throws Exception {
        ColdPathTiming.reset();
        ColdPathTiming.recordCallerInit(42);
        WifCaller caller = caller(8);

        WifCaller.Result first = caller.call("ok", null);
        WifCaller.Result second = caller.call("ok", null);

        JsonNode timing = json(first.body()).get("coldTiming");
        assertThat(timing).isNotNull();
        assertThat(timing.get("caller_init_ms").asLong()).isEqualTo(42);
        assertThat(timing.get("jvm_uptime_at_call_ms").asLong()).isPositive();
        assertThat(timing.get("sts_request_total_ms").asLong()).isGreaterThanOrEqualTo(timing.get("sts_http_send_ms").asLong());
        assertThat(timing.has("target_http_send_ms")).isTrue();
        assertThat(timing.has("call_total_ms")).isTrue();
        JsonNode probe = timing.get("probe");
        assertThat(probe.get("host").asText()).isEqualTo("localhost");
        assertThat(probe.has("dns_ms")).isTrue();
        assertThat(probe.has("tcp_connect_ms")).isTrue();
        assertThat(probe.has("tls_handshake_ms")).as("http endpoint in the test: no TLS step").isFalse();
        assertThat(probe.has("sts_http_send_fresh_connection_ms")).isTrue();
        assertThat(probe.has("sts_http_send_reused_connection_ms")).isTrue();
        // the probe asked STS twice more, the answer of the call itself is unchanged
        assertThat(stsCalls.get()).isEqualTo(4);
        assertThat(json(first.body()).get("result").asText()).isEqualTo("ok");
        // only the first call of the environment is cold
        assertThat(json(second.body()).has("coldTiming")).isFalse();
        long coldLines = 0;
        for (int i = 0; i < appender.list.size(); i++) {
            if (logLine(i).get("wif.stage").asText().equals("cold.timing")) {
                coldLines++;
            }
        }
        assertThat(coldLines).isEqualTo(1);
    }

    @Test
    void nothingSecretIsLoggedOrReturned() throws Exception {
        WifCaller.Result result = caller(8).call("ok", null);

        String everything = json(result.body()).toString();
        for (int i = 0; i < appender.list.size(); i++) {
            everything += new String(encoder.encode(appender.list.get(i)), StandardCharsets.UTF_8);
        }
        assertThat(everything).doesNotContain("SESSION").doesNotContain("AKIDEXAMPLE").doesNotContain(SIGNATURE);
    }
}
