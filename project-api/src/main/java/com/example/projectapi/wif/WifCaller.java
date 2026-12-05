package com.example.projectapi.wif;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The flow behind the Lambda route {@code GET /api/wif/call?case=...&alg=...}:
 * <ol>
 *   <li>get a web identity token from AWS STS ({@link StsWebIdentityClient}, stages {@code sts.request} and
 *       {@code sts.response} are logged there),</li>
 *   <li>call the target service with {@code Authorization: Bearer <token>} (stage {@code ec2.request}),</li>
 *   <li>log and return what the target answered (stage {@code ec2.response}).</li>
 * </ol>
 * The test case changes one thing so the target's validation can be seen to accept and to reject:
 * <pre>
 * ok             a valid token (default)
 * none           no Authorization header at all (no token is requested)
 * tampered       a valid token whose signature is altered
 * expired        a short-lived token, sent only after it has expired
 * wrong-aud      a token for a different audience: AWS refuses it if the role's policy pins the audiences
 * long-duration  a token that lives 900 s: AWS refuses it if the policy caps the lifetime
 * wrong-tag      a different {@code tenant} request tag: AWS refuses it if the policy pins the tag
 * </pre>
 */
public class WifCaller {

    public static final Set<String> CASES =
            Set.of("ok", "none", "tampered", "expired", "wrong-aud", "long-duration", "wrong-tag");
    public static final Set<String> ALGORITHMS = Set.of("ES384", "RS256");

    static final int EXPIRED_CASE_SECONDS = 60;
    static final int EXPIRED_MARGIN_SECONDS = 5;
    static final int LONG_DURATION_SECONDS = 900;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Sleeps; replaced in tests so the {@code expired} case does not wait. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /** HTTP status for the caller of the route and the JSON body. */
    public record Result(int status, Map<String, Object> body) {
    }

    private final WifConfig config;
    private final StsWebIdentityClient sts;
    private final HttpClient http;
    private final WifLog wifLog;
    private final Clock clock;
    private final Sleeper sleeper;
    private final int signatureChars;

    public WifCaller(WifConfig config, StsWebIdentityClient sts, HttpClient http, WifLog wifLog, Clock clock,
                     Sleeper sleeper, int signatureChars) {
        this.config = config;
        this.sts = sts;
        this.http = http;
        this.wifLog = wifLog;
        this.clock = clock;
        this.sleeper = sleeper;
        this.signatureChars = signatureChars;
    }

    /** For the Lambda: credentials and region from the environment, real clock and sleep. */
    public static WifCaller fromEnvironment(WifConfig config) {
        return new WifCaller(config, StsWebIdentityClient.fromEnvironment(),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), new WifLog(),
                Clock.systemUTC(), Thread::sleep, WifRedaction.signatureCharsFromEnv());
    }

    public Result call(String testCase, String algorithm) throws Exception {
        String useCase = testCase == null || testCase.isBlank() ? "ok" : testCase;
        String alg = algorithm == null || algorithm.isBlank() ? config.algorithm() : algorithm;
        if (!CASES.contains(useCase)) {
            return bad("unknown case '" + useCase + "'", "allowed cases", CASES);
        }
        if (!ALGORITHMS.contains(alg)) {
            return bad("unknown alg '" + alg + "'", "allowed algorithms", ALGORITHMS);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("case", useCase);
        body.put("algorithm", alg);
        boolean cold = ColdPathTiming.claimFirstCall();
        Map<String, Object> coldTiming = cold ? new LinkedHashMap<>() : null;
        long callStart = System.nanoTime();
        if (cold) {
            coldTiming.put("jvm_uptime_at_call_ms", ColdPathTiming.jvmUptimeMillis());
            coldTiming.put("caller_init_ms", ColdPathTiming.callerInitMillis());
        }

        String token = null;
        if (!useCase.equals("none")) {
            StsWebIdentityClient.TokenRequest request = tokenRequest(useCase, alg);
            Map<String, Object> requestInfo = new LinkedHashMap<>();
            requestInfo.put("audiences", request.audiences());
            requestInfo.put("durationSeconds", request.durationSeconds());
            requestInfo.put("algorithm", request.signingAlgorithm());
            requestInfo.put("tags", request.tags());
            body.put("request", requestInfo);
            StsWebIdentityClient.TokenResult issued;
            long stsStart = System.nanoTime();
            try {
                issued = sts.getWebIdentityToken(request);
                if (cold) {
                    coldTiming.put("sts_request_total_ms", ColdPathTiming.ms(stsStart, System.nanoTime()));
                    coldTiming.put("sts_http_send_ms", issued.exchange().durationMillis());
                }
            } catch (StsWebIdentityClient.StsException e) {
                body.put("result", "sts-denied");
                Map<String, Object> stsInfo = new LinkedHashMap<>();
                stsInfo.put("code", e.code());
                stsInfo.put("message", e.getMessage());
                stsInfo.put("httpStatus", e.exchange().status());
                body.put("sts", stsInfo);
                return new Result(e.code().startsWith("AccessDenied") ? 403 : 502, body);
            }
            token = issued.token();
            Map<String, Object> tokenInfo = new LinkedHashMap<>();
            tokenInfo.put("expiration", String.valueOf(issued.expiration()));
            tokenInfo.put("header", Jwt.header(token));
            tokenInfo.put("claims", Jwt.claims(token));

            if (useCase.equals("tampered")) {
                token = tamper(token);
                tokenInfo.put("tampered", "first character of the signature changed");
            }
            if (useCase.equals("expired")) {
                long waitMillis = (Jwt.expiresAt(token) - clock.instant().getEpochSecond()) * 1000
                        + EXPIRED_MARGIN_SECONDS * 1000L;
                if (waitMillis > 0) {
                    sleeper.sleep(waitMillis);
                }
                tokenInfo.put("waitedSeconds", Math.max(0, waitMillis) / 1000);
            }
            tokenInfo.put("jwt", WifRedaction.token(token, signatureChars));
            body.put("token", tokenInfo);
        } else {
            body.put("token", null);
        }

        String url = config.targetUrl() + WifConfig.TARGET_PATH;
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        if (token != null) {
            headers.put("Authorization", "Bearer " + token);
        }
        wifLog.ec2Request(useCase, "GET", url, headers);

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET();
        headers.forEach(builder::header);
        long start = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            wifLog.ec2Error(useCase, url, e);
            body.put("result", "target-unreachable");
            Map<String, Object> failed = new LinkedHashMap<>();
            failed.put("url", url);
            failed.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
            body.put("target", failed);
            return new Result(502, body);
        }
        long durationMillis = (System.nanoTime() - start) / 1_000_000;
        Map<String, String> responseHeaders = new LinkedHashMap<>();
        new java.util.TreeMap<>(response.headers().map())
                .forEach((name, values) -> responseHeaders.put(name, String.join(", ", values)));
        wifLog.ec2Response(useCase, response.statusCode(), responseHeaders, response.body(), durationMillis);
        if (cold) {
            coldTiming.put("target_http_send_ms", durationMillis);
            coldTiming.put("call_total_ms", ColdPathTiming.ms(callStart, System.nanoTime()));
            coldTiming.put("probe", probe(tokenRequest("ok", alg)));
            wifLog.coldTiming(coldTiming);
            body.put("coldTiming", coldTiming);
        }

        Map<String, Object> target = new LinkedHashMap<>();
        target.put("url", url);
        target.put("status", response.statusCode());
        target.put("body", parseJsonOrText(response.body()));
        body.put("target", target);
        body.put("result", response.statusCode() / 100 == 2 ? "ok" : "rejected-by-target");
        return new Result(200, body);
    }

    /**
     * Repeats the network work of the first call on the now warm JVM: DNS, TCP and TLS on a plain socket, then the same
     * token request through a new HTTP client (fresh connection) and through the existing one (reused connection).
     * Failures are recorded, never thrown: the probe must not change the answer of the call.
     */
    private Map<String, Object> probe(StsWebIdentityClient.TokenRequest request) {
        Map<String, Object> out = new LinkedHashMap<>(ColdPathTiming.probeNetwork(sts.endpoint()));
        try {
            StsWebIdentityClient fresh = sts.withNewHttpClient();
            out.put("sts_http_send_fresh_connection_ms", fresh.getWebIdentityToken(request).exchange().durationMillis());
        } catch (Exception e) {
            out.put("sts_fresh_connection_error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        try {
            out.put("sts_http_send_reused_connection_ms", sts.getWebIdentityToken(request).exchange().durationMillis());
        } catch (Exception e) {
            out.put("sts_reused_connection_error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return out;
    }

    private StsWebIdentityClient.TokenRequest tokenRequest(String testCase, String alg) {
        List<String> audiences = config.audiences();
        int duration = config.durationSeconds();
        Map<String, String> tags = new LinkedHashMap<>(config.requestTags());
        switch (testCase) {
            case "wrong-aud" -> audiences = List.of("example:other");
            case "long-duration" -> duration = LONG_DURATION_SECONDS;
            case "wrong-tag" -> tags.put("tenant", "other");
            case "expired" -> duration = EXPIRED_CASE_SECONDS;
            default -> {
            }
        }
        return new StsWebIdentityClient.TokenRequest(audiences, duration, alg, tags);
    }

    /** Changes the first character of the signature, which always changes the decoded signature bytes. */
    static String tamper(String jwt) {
        int dot = jwt.lastIndexOf('.');
        char first = jwt.charAt(dot + 1);
        char replacement = first == 'A' ? 'B' : 'A';
        return jwt.substring(0, dot + 1) + replacement + jwt.substring(dot + 2);
    }

    private static Object parseJsonOrText(String text) {
        try {
            return MAPPER.readValue(text, Object.class);
        } catch (Exception e) {
            return text;
        }
    }

    private static Result bad(String error, String listName, Set<String> allowed) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put(listName, new java.util.TreeSet<>(allowed));
        return new Result(400, body);
    }
}
