package com.example.projectapi.wif;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * AWS Signature Version 4 request signing (no AWS SDK).
 * <p>
 * Implements the documented algorithm: canonical request, string to sign, derived signing key
 * and the {@code Authorization} header. The intermediate values are returned so callers can log
 * exactly what was signed.
 *
 * @see <a href="https://docs.aws.amazon.com/IAM/latest/UserGuide/reference_sigv-create-signed-request.html">Create a signed AWS API request</a>
 */
public final class SigV4Signer {

    public static final String ALGORITHM = "AWS4-HMAC-SHA256";

    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private SigV4Signer() {
    }

    /** AWS credentials; {@code sessionToken} is null for long-term keys. */
    public record Credentials(String accessKeyId, String secretAccessKey, String sessionToken) {

        /** Reads the credentials Lambda (and the AWS CLI export) put in the environment. */
        public static Credentials fromEnvironment() {
            String accessKeyId = System.getenv("AWS_ACCESS_KEY_ID");
            String secretAccessKey = System.getenv("AWS_SECRET_ACCESS_KEY");
            if (accessKeyId == null || secretAccessKey == null) {
                throw new IllegalStateException("AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY are not set");
            }
            return new Credentials(accessKeyId, secretAccessKey, System.getenv("AWS_SESSION_TOKEN"));
        }
    }

    /**
     * Result of signing.
     *
     * @param headers          all headers to send, in signing order, including {@code Authorization}
     *                         ({@code host} included for logging; HTTP clients set it themselves)
     * @param canonicalRequest the SigV4 canonical request
     * @param stringToSign     the SigV4 string to sign
     * @param credentialScope  {@code <date>/<region>/<service>/aws4_request}
     * @param signature        hex signature
     */
    public record SignedRequest(Map<String, String> headers, String canonicalRequest, String stringToSign,
                                String credentialScope, String signature) {
    }

    /**
     * Signs a request.
     *
     * @param method  HTTP method
     * @param uri     full request URI (path and query are canonicalised)
     * @param headers extra headers to sign, e.g. {@code content-type}
     * @param payload request body (empty array for none)
     * @param region  signing region, e.g. {@code us-east-1}
     * @param service signing service name, e.g. {@code sts}
     * @param now     request time
     */
    public static SignedRequest sign(String method, URI uri, Map<String, String> headers, byte[] payload,
                                     String region, String service, Credentials credentials, Instant now) {
        String amzDate = AMZ_DATE.format(now);
        String dateStamp = DATE_STAMP.format(now);

        // Lowercase names, trimmed values, sorted by name.
        TreeMap<String, String> signed = new TreeMap<>();
        headers.forEach((name, value) -> signed.put(name.toLowerCase(Locale.ROOT), value.trim().replaceAll(" +", " ")));
        signed.put("host", uri.getPort() == -1 ? uri.getHost() : uri.getHost() + ":" + uri.getPort());
        signed.put("x-amz-date", amzDate);
        if (credentials.sessionToken() != null && !credentials.sessionToken().isEmpty()) {
            signed.put("x-amz-security-token", credentials.sessionToken());
        }

        String canonicalHeaders = signed.entrySet().stream()
                .map(e -> e.getKey() + ":" + e.getValue() + "\n")
                .collect(Collectors.joining());
        String signedHeaders = String.join(";", signed.keySet());

        String canonicalRequest = String.join("\n",
                method.toUpperCase(Locale.ROOT),
                canonicalPath(uri),
                canonicalQuery(uri),
                canonicalHeaders,
                signedHeaders,
                hex(sha256(payload)));

        String credentialScope = dateStamp + "/" + region + "/" + service + "/aws4_request";
        String stringToSign = String.join("\n",
                ALGORITHM,
                amzDate,
                credentialScope,
                hex(sha256(canonicalRequest.getBytes(StandardCharsets.UTF_8))));

        byte[] signingKey = hmac(hmac(hmac(hmac(
                ("AWS4" + credentials.secretAccessKey()).getBytes(StandardCharsets.UTF_8),
                dateStamp), region), service), "aws4_request");
        String signature = hex(hmac(signingKey, stringToSign));

        Map<String, String> out = new LinkedHashMap<>(signed);
        out.put("authorization", ALGORITHM + " Credential=" + credentials.accessKeyId() + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature);
        return new SignedRequest(out, canonicalRequest, stringToSign, credentialScope, signature);
    }

    /** RFC 3986 percent-encoding as SigV4 requires (unreserved characters stay as they are). */
    public static String uriEncode(String value) {
        StringBuilder sb = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~') {
                sb.append(c);
            } else {
                sb.append('%').append(String.format("%02X", b & 0xff));
            }
        }
        return sb.toString();
    }

    private static String canonicalPath(URI uri) {
        String path = uri.getRawPath();
        return path == null || path.isEmpty() ? "/" : path;
    }

    private static String canonicalQuery(URI uri) {
        String query = uri.getRawQuery();
        if (query == null || query.isEmpty()) {
            return "";
        }
        return Arrays.stream(query.split("&"))
                .map(p -> p.contains("=") ? p : p + "=")
                .sorted()
                .collect(Collectors.joining("&"));
    }

    static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] data) {
        return HexFormat.of().formatHex(data);
    }
}
