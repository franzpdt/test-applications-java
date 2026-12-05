package com.example.projectapi.wif;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes secrets before WIF exchanges are logged.
 * <ul>
 *   <li>AWS session token, access key ID and SigV4 signature of the request are replaced by
 *       {@value #REDACTED}.</li>
 *   <li>A JWT keeps its header and payload (they are what the logs are for). How much of its signature
 *       is kept is a setting: by default all of it ({@value #FULL_NAME}, so the logged token can be decoded and
 *       verified), or the first N characters. A token only lives for the requested seconds and is
 *       bound to its audiences, but a complete logged token can be replayed until it expires.</li>
 * </ul>
 * The setting is the environment variable {@value #ENV}: {@code full} (default) or a number of characters.
 */
final class WifRedaction {

    static final String REDACTED = "<redacted>";
    static final String ENV = "WIF_LOG_SIGNATURE_CHARS";
    static final String FULL_NAME = "full";
    /** Keep the whole signature. */
    static final int FULL = Integer.MAX_VALUE;
    /** Used when the setting is not a number: the safe direction. */
    static final int FALLBACK_CHARS = 8;

    private static final Pattern CREDENTIAL = Pattern.compile("(Credential=)[^/,\\s]+");
    private static final Pattern SIGNATURE = Pattern.compile("(Signature=)[0-9a-fA-F]+");
    private static final Pattern CANONICAL_TOKEN = Pattern.compile("(?m)^(x-amz-security-token:).*$");
    private static final Pattern JWT = Pattern.compile("(eyJ[A-Za-z0-9_-]+\\.eyJ[A-Za-z0-9_-]+\\.)([A-Za-z0-9_-]+)");

    private WifRedaction() {
    }

    /** Request headers with the session token and the credentials in {@code authorization} removed. */
    static Map<String, String> headers(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        headers.forEach((name, value) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("x-amz-security-token")) {
                out.put(name, REDACTED);
            } else if (lower.equals("authorization")) {
                out.put(name, SIGNATURE.matcher(CREDENTIAL.matcher(value).replaceAll("$1" + REDACTED))
                        .replaceAll("$1" + REDACTED));
            } else {
                out.put(name, value);
            }
        });
        return out;
    }

    /** SigV4 canonical request: the signed {@code x-amz-security-token} line loses its value. */
    static String canonicalRequest(String canonicalRequest) {
        return CANONICAL_TOKEN.matcher(canonicalRequest).replaceAll("$1" + REDACTED);
    }

    /** Number of signature characters to log, from {@value #ENV}: {@code full} (default) or a number. */
    static int signatureCharsFromEnv() {
        return parseSignatureChars(System.getenv(ENV));
    }

    static int parseSignatureChars(String value) {
        if (value == null || value.isBlank() || value.trim().equalsIgnoreCase(FULL_NAME)) {
            return FULL;
        }
        try {
            return Math.max(0, Integer.parseInt(value.trim()));
        } catch (NumberFormatException e) {
            return FALLBACK_CHARS;
        }
    }

    /**
     * Cuts the signature of every JWT in the text (for example in an XML response body) to its first
     * {@code signatureChars} characters; {@link #FULL} keeps it whole.
     */
    static String text(String text, int signatureChars) {
        Matcher m = JWT.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + shorten(m.group(2), signatureChars)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** A JWT with its signature cut to {@code signatureChars} characters. */
    static String token(String jwt, int signatureChars) {
        return text(jwt, signatureChars);
    }

    private static String shorten(String signature, int signatureChars) {
        return signature.length() <= signatureChars ? signature : signature.substring(0, signatureChars) + "…";
    }
}
