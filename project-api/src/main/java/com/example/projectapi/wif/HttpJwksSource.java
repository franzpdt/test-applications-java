package com.example.projectapi.wif;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gets the issuer's public keys over HTTP and caches them.
 * <ul>
 *   <li>The discovery document is fetched from the <b>pinned</b> issuer URL only, and its {@code issuer} must
 *       equal that URL and its {@code jwks_uri} must be on the same host (no key fetch from anywhere else).</li>
 *   <li>The key set is cached for its {@code Cache-Control: max-age} (AWS: 3600 s; the discovery document 86400 s).</li>
 *   <li>A {@code kid} that is not in the cached set triggers one refetch, at most once per minute.</li>
 * </ul>
 * Every lookup logs a {@code ec2.jwks} line (cache hit, miss or refresh, status, key ids).
 */
public final class HttpJwksSource implements JwksSource {

    static final long DEFAULT_DISCOVERY_SECONDS = 86_400;
    static final long DEFAULT_JWKS_SECONDS = 3_600;
    static final long MIN_REFETCH_SECONDS = 60;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern MAX_AGE = Pattern.compile("max-age=(\\d+)");

    private final String issuer;
    private final HttpClient http;
    private final Clock clock;
    private final WifLog wifLog;

    private String jwksUri;
    private Instant discoveryExpires = Instant.EPOCH;
    private Map<String, Jwk> keys = Map.of();
    private Instant keysFetchedAt = Instant.EPOCH;
    private Instant keysExpires = Instant.EPOCH;

    public HttpJwksSource(String issuer, HttpClient http, Clock clock, WifLog wifLog) {
        this.issuer = issuer;
        this.http = http;
        this.clock = clock;
        this.wifLog = wifLog;
    }

    public static HttpJwksSource forIssuer(String issuer, WifLog wifLog) {
        return new HttpJwksSource(issuer, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                Clock.systemUTC(), wifLog);
    }

    @Override
    public synchronized Jwk key(String kid) throws IOException {
        Instant now = clock.instant();
        boolean expired = !now.isBefore(keysExpires);
        if (expired) {
            fetchKeys(keysFetchedAt.equals(Instant.EPOCH) ? "miss" : "expired");
        } else {
            wifLog.ec2Jwks(jwksUri, "jwks", "hit", null, Duration.between(now, keysExpires).toSeconds(),
                    new ArrayList<>(keys.keySet()), 0, null);
        }
        Jwk key = keys.get(kid);
        if (key == null && !expired && Duration.between(keysFetchedAt, now).toSeconds() >= MIN_REFETCH_SECONDS) {
            fetchKeys("unknown-kid");
            key = keys.get(kid);
        }
        return key;
    }

    private void fetchKeys(String reason) throws IOException {
        discover();
        Fetched fetched = get(jwksUri, "jwks", reason);
        try {
            Map<String, Jwk> parsed = new LinkedHashMap<>();
            for (JsonNode jwk : MAPPER.readTree(fetched.body).path("keys")) {
                Jwk key = JwkKeys.parse(jwk);
                if (key != null) {
                    parsed.put(key.kid(), key);
                }
            }
            keys = parsed;
        } catch (Exception e) {
            throw new IOException("unusable key set from " + jwksUri + ": " + e.getMessage(), e);
        }
        Instant now = clock.instant();
        keysFetchedAt = now;
        keysExpires = now.plusSeconds(fetched.maxAge > 0 ? fetched.maxAge : DEFAULT_JWKS_SECONDS);
        wifLog.ec2Jwks(jwksUri, "jwks", reason, fetched.status, fetched.maxAge, new ArrayList<>(keys.keySet()),
                fetched.durationMillis, null);
    }

    private void discover() throws IOException {
        Instant now = clock.instant();
        if (jwksUri != null && now.isBefore(discoveryExpires)) {
            return;
        }
        String url = issuer + "/.well-known/openid-configuration";
        String reason = jwksUri == null ? "miss" : "expired";
        Fetched fetched = get(url, "discovery", reason);
        try {
            JsonNode doc = MAPPER.readTree(fetched.body);
            if (!issuer.equals(doc.path("issuer").asText())) {
                throw new IOException("discovery document names issuer '" + doc.path("issuer").asText()
                        + "', not the pinned '" + issuer + "'");
            }
            URI uri = URI.create(doc.path("jwks_uri").asText());
            if (!URI.create(issuer).getHost().equals(uri.getHost())) {
                throw new IOException("jwks_uri host '" + uri.getHost() + "' differs from the issuer host");
            }
            jwksUri = uri.toString();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("unusable discovery document from " + url + ": " + e.getMessage(), e);
        }
        discoveryExpires = now.plusSeconds(fetched.maxAge > 0 ? fetched.maxAge : DEFAULT_DISCOVERY_SECONDS);
        wifLog.ec2Jwks(url, "discovery", reason, fetched.status, fetched.maxAge, null, fetched.durationMillis, null);
    }

    private record Fetched(int status, String body, long maxAge, long durationMillis) {
    }

    private Fetched get(String url, String kind, String reason) throws IOException {
        long start = System.nanoTime();
        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (response.statusCode() != 200) {
                String error = "HTTP " + response.statusCode() + ": " + response.body();
                wifLog.ec2Jwks(url, kind, reason, response.statusCode(), null, null, ms, error);
                throw new LoggedIOException(url + " answered " + error);
            }
            long maxAge = 0;
            Matcher m = MAX_AGE.matcher(response.headers().firstValue("cache-control").orElse(""));
            if (m.find()) {
                maxAge = Long.parseLong(m.group(1));
            }
            return new Fetched(response.statusCode(), response.body(), maxAge, ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while fetching " + url, e);
        } catch (LoggedIOException e) {
            throw e;
        } catch (IOException e) {
            String message = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            wifLog.ec2Jwks(url, kind, reason, null, null, null, (System.nanoTime() - start) / 1_000_000, message);
            throw new IOException(url + " not reachable: " + message, e);
        }
    }

    /** An error that has already been logged as an {@code ec2.jwks} line. */
    private static final class LoggedIOException extends IOException {
        LoggedIOException(String message) {
            super(message);
        }
    }
}
