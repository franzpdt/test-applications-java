package com.example.projectapi.wif;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Settings of the Lambda route {@code /api/wif/call}, from environment variables:
 * <pre>
 * WIF_TARGET_URL     base URL of the service that validates the token, e.g. http://10.0.1.25:5000   (required)
 * WIF_AUDIENCES      comma-separated audiences for the token, 1-10 values                            (required)
 * WIF_DURATION       token lifetime in seconds, 60-3600                                              (default 120)
 * WIF_REQUEST_TAGS   comma-separated key=value pairs that become the request_tags claim              (default none)
 * WIF_ALG            signing algorithm, ES384 or RS256                                               (default ES384)
 * </pre>
 * Without {@code WIF_TARGET_URL} and {@code WIF_AUDIENCES} the route is not available.
 */
public record WifConfig(String targetUrl, List<String> audiences, int durationSeconds,
                        Map<String, String> requestTags, String algorithm) {

    public static final String TARGET_PATH = "/api/wif/whoami";

    /** The configuration from the environment, or null if WIF is not configured. */
    public static WifConfig fromEnvironment() {
        return parse(System.getenv());
    }

    static WifConfig parse(Map<String, String> env) {
        String target = blankToNull(env.get("WIF_TARGET_URL"));
        String audiences = blankToNull(env.get("WIF_AUDIENCES"));
        if (target == null || audiences == null) {
            return null;
        }
        List<String> aud = new ArrayList<>();
        for (String a : audiences.split(",")) {
            if (!a.isBlank()) {
                aud.add(a.trim());
            }
        }
        Map<String, String> tags = new LinkedHashMap<>();
        String rawTags = blankToNull(env.get("WIF_REQUEST_TAGS"));
        if (rawTags != null) {
            for (String pair : rawTags.split(",")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    tags.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
                }
            }
        }
        int duration = 120;
        String rawDuration = blankToNull(env.get("WIF_DURATION"));
        if (rawDuration != null) {
            duration = Integer.parseInt(rawDuration.trim());
        }
        String alg = blankToNull(env.get("WIF_ALG"));
        return new WifConfig(target.replaceAll("/+$", ""), List.copyOf(aud), duration, tags,
                alg == null ? "ES384" : alg.trim());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
