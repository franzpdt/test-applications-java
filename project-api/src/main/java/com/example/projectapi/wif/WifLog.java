package com.example.projectapi.wif;

import net.logstash.logback.marker.Markers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structured log lines for the WIF token flow, one per stage, all with the field {@code wif.stage}:
 * <pre>
 * sts.request    the signed request to AWS STS, including the SigV4 canonical request and string to sign
 * sts.response   AWS' answer: status, headers, raw body, and the decoded token header and claims
 * ec2.request    the call to the target service with the token as {@code Authorization: Bearer}
 * ec2.response   the target's answer (what it made of the token)
 * ec2.received   on the target: the incoming request, with all headers
 * ec2.jwks       on the target: a lookup of the issuer's keys (cache hit, miss, refresh)
 * ec2.check      on the target: one line per validation check
 * ec2.decision   on the target: the verdict
 * </pre>
 * The fields are JSON attributes with the Lambda's Logstash encoder (and carry the OneAgent trace
 * ids from the MDC); the message text is a short summary. Secrets are removed by
 * {@link WifRedaction}; how much of a token's signature is logged is set by
 * {@code WIF_LOG_SIGNATURE_CHARS} ({@code full} by default, or a number of characters).
 */
public class WifLog {

    private static final Logger LOG = LoggerFactory.getLogger("wif");

    private final int signatureChars;

    /** Signature characters to log from the environment ({@code WIF_LOG_SIGNATURE_CHARS}). */
    public WifLog() {
        this(WifRedaction.signatureCharsFromEnv());
    }

    /** @param signatureChars first N characters of a token's signature to log; {@code Integer.MAX_VALUE} = all */
    public WifLog(int signatureChars) {
        this.signatureChars = signatureChars;
    }

    /** Stage 1: the request to STS, logged just before it is sent. */
    public void stsRequest(String method, String url, Map<String, String> headers, String body,
                           String canonicalRequest, String stringToSign) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "sts.request");
        fields.put("http.request.method", method);
        fields.put("http.url", url);
        fields.put("http.request.headers", WifRedaction.headers(headers));
        fields.put("http.request.body", body);
        fields.put("sigv4.canonical_request", WifRedaction.canonicalRequest(canonicalRequest));
        fields.put("sigv4.string_to_sign", stringToSign);
        LOG.info(Markers.appendEntries(fields), "wif sts.request: {} {}", method, url);
    }

    /**
     * Stage 2: AWS' answer.
     *
     * @param token        the issued JWT, or null if the call failed
     * @param errorCode    STS error code, or null on success
     * @param errorMessage STS error message, or null on success
     */
    public void stsResponse(StsWebIdentityClient.Exchange exchange, String token, String errorCode,
                            String errorMessage) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "sts.response");
        fields.put("http.response.status_code", exchange.status());
        fields.put("http.response.headers", flatten(exchange.responseHeaders()));
        fields.put("http.response.body", WifRedaction.text(exchange.responseBody(), signatureChars));
        fields.put("duration_ms", exchange.durationMillis());
        if (token != null) {
            addDecoded(fields, token);
            LOG.info(Markers.appendEntries(fields), "wif sts.response: HTTP {} in {} ms, token {}",
                    exchange.status(), exchange.durationMillis(), WifRedaction.token(token, signatureChars));
        } else {
            fields.put("sts.error.code", errorCode);
            fields.put("sts.error.message", errorMessage);
            LOG.warn(Markers.appendEntries(fields), "wif sts.response: HTTP {} {}: {}",
                    exchange.status(), errorCode, errorMessage);
        }
    }

    /**
     * Stage 3: the call to the target service, logged just before it is sent. The
     * {@code Authorization} header is logged as sent, with the token's signature cut as configured.
     *
     * @param testCase the test case of the route ({@code ok}, {@code tampered}, ...)
     */
    public void ec2Request(String testCase, String method, String url, Map<String, String> headers) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "ec2.request");
        fields.put("wif.case", testCase);
        fields.put("http.request.method", method);
        fields.put("http.url", url);
        fields.put("http.request.headers", bearerHeaders(headers));
        fields.put("wif.token_sent", headers.keySet().stream().anyMatch(h -> h.equalsIgnoreCase("authorization")));
        LOG.info(Markers.appendEntries(fields), "wif ec2.request: {} {} (case {})", method, url, testCase);
    }

    /** Stage 3, answer: what the target service said. */
    public void ec2Response(String testCase, int status, Map<String, String> headers, String body, long durationMillis) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "ec2.response");
        fields.put("wif.case", testCase);
        fields.put("http.response.status_code", status);
        fields.put("http.response.headers", headers);
        fields.put("http.response.body", body);
        fields.put("duration_ms", durationMillis);
        if (status >= 200 && status < 300) {
            LOG.info(Markers.appendEntries(fields), "wif ec2.response: HTTP {} in {} ms (case {})", status,
                    durationMillis, testCase);
        } else {
            LOG.warn(Markers.appendEntries(fields), "wif ec2.response: HTTP {} in {} ms (case {})", status,
                    durationMillis, testCase);
        }
    }

    /** Stage 3, failure: the target could not be reached at all. */
    public void ec2Error(String testCase, String url, Exception error) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "ec2.response");
        fields.put("wif.case", testCase);
        fields.put("http.url", url);
        fields.put("error.type", error.getClass().getName());
        fields.put("error.message", String.valueOf(error.getMessage()));
        LOG.warn(Markers.appendEntries(fields), "wif ec2.response: {} calling {} (case {}): {}",
                error.getClass().getSimpleName(), url, testCase, error.getMessage());
    }

    /** Target side: the incoming request. All headers are logged (the OneAgent's trace headers among them). */
    public void ec2Received(String method, String path, String remoteAddress, Map<String, String> headers) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "ec2.received");
        fields.put("http.request.method", method);
        fields.put("url.path", path);
        fields.put("client.address", remoteAddress);
        fields.put("http.request.headers", bearerHeaders(headers));
        fields.put("wif.token_present", headers.keySet().stream().anyMatch(h -> h.equalsIgnoreCase("authorization")));
        LOG.info(Markers.appendEntries(fields), "wif ec2.received: {} {} from {}", method, path, remoteAddress);
    }

    /** Target side: a lookup of the issuer's keys. {@code cache} is hit, miss, expired or unknown-kid. */
    public void ec2Jwks(String url, String kind, String cache, Integer status, Long maxAgeSeconds, List<String> kids,
                        long durationMillis, String error) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "ec2.jwks");
        fields.put("wif.jwks.kind", kind);
        fields.put("wif.jwks.cache", cache);
        fields.put("http.url", url);
        fields.put("http.response.status_code", status);
        fields.put("wif.jwks.max_age_or_ttl_seconds", maxAgeSeconds);
        fields.put("wif.jwks.kids", kids);
        fields.put("duration_ms", durationMillis);
        if (error == null) {
            LOG.info(Markers.appendEntries(fields), "wif ec2.jwks: {} {} ({})", kind, cache, url);
        } else {
            fields.put("error.message", error);
            LOG.warn(Markers.appendEntries(fields), "wif ec2.jwks: {} {} failed ({}): {}", kind, cache, url, error);
        }
    }

    /** Target side: one validation check; {@code result} is pass, fail or skipped. */
    public void ec2Check(String check, String result, String detail) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "ec2.check");
        fields.put("wif.check", check);
        fields.put("wif.check.result", result);
        fields.put("wif.check.detail", detail);
        if (result.equals("fail")) {
            LOG.warn(Markers.appendEntries(fields), "wif ec2.check: {} FAIL: {}", check, detail);
        } else {
            LOG.info(Markers.appendEntries(fields), "wif ec2.check: {} {}: {}", check, result, detail);
        }
    }

    /**
     * Target side: the verdict, with everything needed to understand it from this one line: the <b>whole</b> token as
     * received (always complete, whatever {@code WIF_LOG_SIGNATURE_CHARS} says), its decoded header and claims, and the
     * result of every check.
     */
    public void ec2Decision(int status, boolean valid, String reason, List<String> failedChecks,
                            List<WifValidator.Check> checks, Map<String, Object> identity, String token,
                            Object header, Object claims) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "ec2.decision");
        fields.put("http.response.status_code", status);
        fields.put("wif.valid", valid);
        fields.put("wif.reason", reason);
        fields.put("wif.failed_checks", failedChecks);
        fields.put("wif.checks", checks);
        fields.put("wif.identity", identity);
        fields.put("wif.token", token);
        fields.put("token.header", header);
        fields.put("token.claims", claims);
        if (valid) {
            LOG.info(Markers.appendEntries(fields), "wif ec2.decision: HTTP {} token accepted, all {} checks passed or skipped",
                    status, checks.size());
        } else {
            LOG.warn(Markers.appendEntries(fields), "wif ec2.decision: HTTP {} token rejected: {} failed ({})", status,
                    failedChecks.size(), String.join(", ", failedChecks));
        }
    }

    /** The timing of the first call in an execution environment (see {@link ColdPathTiming}). */
    public void coldTiming(Map<String, Object> timing) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wif.stage", "cold.timing");
        fields.put("wif.cold", timing);
        LOG.info(Markers.appendEntries(fields), "wif cold.timing: {}", timing);
    }

    private Map<String, String> bearerHeaders(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        headers.forEach((name, value) -> out.put(name,
                name.equalsIgnoreCase("authorization") ? WifRedaction.text(value, signatureChars) : value));
        return out;
    }

    private static void addDecoded(Map<String, Object> fields, String token) {
        try {
            fields.put("token.header", Jwt.header(token));
            fields.put("token.claims", Jwt.claims(token));
        } catch (Exception e) {
            fields.put("token.decode_error", e.toString());
        }
    }

    private static Map<String, String> flatten(Map<String, List<String>> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        new java.util.TreeMap<>(headers).forEach((name, values) -> out.put(name, String.join(", ", values)));
        return out;
    }
}
