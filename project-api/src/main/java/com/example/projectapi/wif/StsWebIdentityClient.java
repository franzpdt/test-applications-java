package com.example.projectapi.wif;

import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal AWS STS client for {@code GetWebIdentityToken} (outbound identity federation), without
 * the AWS SDK: a form-encoded Query API {@code POST} to the regional STS endpoint, signed with
 * {@link SigV4Signer}, and an XML response.
 * <p>
 * Every call returns the full {@link Exchange} (request, signing steps, raw response) so the
 * caller can log exactly what went over the wire. The exchange holds secrets (session token,
 * signature, the issued JWT); redact before logging.
 *
 * @see <a href="https://docs.aws.amazon.com/STS/latest/APIReference/API_GetWebIdentityToken.html">GetWebIdentityToken</a>
 */
public final class StsWebIdentityClient {

    static final String API_VERSION = "2011-06-15";
    private static final String CONTENT_TYPE = "application/x-www-form-urlencoded; charset=utf-8";

    private final String region;
    private final URI endpoint;
    private final SigV4Signer.Credentials credentials;
    private final HttpClient http;
    private final Clock clock;
    private final WifLog wifLog;

    /**
     * @param region STS region; the token API is only on regional endpoints, not the global one
     * @param wifLog logs the request and the response (stages {@code sts.request} / {@code sts.response});
     *               null disables logging
     */
    public StsWebIdentityClient(String region, SigV4Signer.Credentials credentials, HttpClient http, Clock clock,
                                WifLog wifLog) {
        this(URI.create("https://sts." + region + ".amazonaws.com/"), region, credentials, http, clock, wifLog);
    }

    /** For tests: a different endpoint (the signing region stays {@code region}). */
    StsWebIdentityClient(URI endpoint, String region, SigV4Signer.Credentials credentials, HttpClient http,
                         Clock clock, WifLog wifLog) {
        this.region = region;
        this.endpoint = endpoint;
        this.credentials = credentials;
        this.http = http;
        this.clock = clock;
        this.wifLog = wifLog;
    }

    /** The STS endpoint this client sends to. */
    URI endpoint() {
        return endpoint;
    }

    /** The same client with a new HTTP client (a fresh connection); used by the cold-path probe. */
    StsWebIdentityClient withNewHttpClient() {
        return new StsWebIdentityClient(endpoint, region, credentials,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), clock, wifLog);
    }

    /** Uses {@code AWS_REGION} and the credentials from the environment (as set by Lambda); logs both stages. */
    public static StsWebIdentityClient fromEnvironment() {
        String region = System.getenv().getOrDefault("AWS_REGION", "us-east-1");
        return new StsWebIdentityClient(region, SigV4Signer.Credentials.fromEnvironment(),
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), Clock.systemUTC(), new WifLog());
    }

    /**
     * Token request parameters.
     *
     * @param audiences        1–10 values for the {@code aud} claim
     * @param durationSeconds  60–3600
     * @param signingAlgorithm {@code ES384} or {@code RS256}
     * @param tags             become the {@code request_tags} claim (needs {@code sts:TagGetWebIdentityToken})
     */
    public record TokenRequest(List<String> audiences, int durationSeconds, String signingAlgorithm,
                               Map<String, String> tags) {
    }

    /** What went over the wire. Contains secrets; redact before logging. */
    public record Exchange(String method, String url, Map<String, String> requestHeaders, String requestBody,
                           String canonicalRequest, String stringToSign, int status,
                           Map<String, List<String>> responseHeaders, String responseBody, long durationMillis) {
    }

    /** A successful call: the JWT, its expiration as reported by STS, and the exchange. */
    public record TokenResult(String token, Instant expiration, Exchange exchange) {
    }

    /** STS returned an error (e.g. {@code AccessDenied} when IAM conditions don't match). */
    public static final class StsException extends RuntimeException {
        private final String code;
        private final transient Exchange exchange;

        StsException(String code, String message, Exchange exchange) {
            super(code + ": " + message);
            this.code = code;
            this.exchange = exchange;
        }

        public String code() {
            return code;
        }

        public Exchange exchange() {
            return exchange;
        }
    }

    public TokenResult getWebIdentityToken(TokenRequest request) throws Exception {
        String body = formBody(request);
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        SigV4Signer.SignedRequest signed = SigV4Signer.sign("POST", endpoint, Map.of("content-type", CONTENT_TYPE),
                payload, region, "sts", credentials, clock.instant());

        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        // The JDK client sets Host itself and refuses it as a user header; it is the same value.
        signed.headers().forEach((name, value) -> {
            if (!name.equals("host")) {
                builder.header(name, value);
            }
        });

        if (wifLog != null) {
            wifLog.stsRequest("POST", endpoint.toString(), signed.headers(), body, signed.canonicalRequest(),
                    signed.stringToSign());
        }
        long start = System.nanoTime();
        HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        long durationMillis = (System.nanoTime() - start) / 1_000_000;

        Exchange exchange = new Exchange("POST", endpoint.toString(), signed.headers(), body,
                signed.canonicalRequest(), signed.stringToSign(), response.statusCode(),
                response.headers().map(), response.body(), durationMillis);

        Document xml;
        try {
            xml = parseXml(response.body());
        } catch (Exception e) {
            logResponse(exchange, null, "UnparsableResponse", e.getMessage());
            throw e;
        }
        if (response.statusCode() != 200) {
            String code = text(xml, "Code", "HTTP " + response.statusCode());
            String message = text(xml, "Message", response.body());
            logResponse(exchange, null, code, message);
            throw new StsException(code, message, exchange);
        }
        String token = text(xml, "WebIdentityToken", null);
        if (token == null) {
            logResponse(exchange, null, "MissingToken", "no WebIdentityToken in response");
            throw new StsException("MissingToken", "no WebIdentityToken in response", exchange);
        }
        logResponse(exchange, token, null, null);
        String expiration = text(xml, "Expiration", null);
        return new TokenResult(token, expiration == null ? null : Instant.parse(expiration), exchange);
    }

    private void logResponse(Exchange exchange, String token, String errorCode, String errorMessage) {
        if (wifLog != null) {
            wifLog.stsResponse(exchange, token, errorCode, errorMessage);
        }
    }

    /** Query API form body, parameters in a stable order. */
    static String formBody(TokenRequest request) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("Action", "GetWebIdentityToken");
        params.put("Version", API_VERSION);
        for (int i = 0; i < request.audiences().size(); i++) {
            params.put("Audience.member." + (i + 1), request.audiences().get(i));
        }
        params.put("DurationSeconds", Integer.toString(request.durationSeconds()));
        params.put("SigningAlgorithm", request.signingAlgorithm());
        int n = 1;
        for (Map.Entry<String, String> tag : request.tags().entrySet()) {
            params.put("Tags.member." + n + ".Key", tag.getKey());
            params.put("Tags.member." + n + ".Value", tag.getValue());
            n++;
        }
        List<String> pairs = new ArrayList<>();
        params.forEach((k, v) -> pairs.add(SigV4Signer.uriEncode(k) + "=" + SigV4Signer.uriEncode(v)));
        return String.join("&", pairs);
    }

    static Document parseXml(String body) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    /** Text of the first element with this local name (any namespace), or the fallback. */
    static String text(Document xml, String localName, String fallback) {
        NodeList nodes = xml.getElementsByTagNameNS("*", localName);
        return nodes.getLength() == 0 ? fallback : nodes.item(0).getTextContent().trim();
    }
}
