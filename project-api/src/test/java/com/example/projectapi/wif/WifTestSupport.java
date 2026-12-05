package com.example.projectapi.wif;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Test keys, a stand-in issuer (discovery document + key set over HTTP) and a token minter. */
final class WifTestSupport {

    static final ObjectMapper MAPPER = new ObjectMapper();
    static final long NOW = 2_000_000_000L;
    static final String ACCOUNT = "123456789012";
    static final String FUNCTION_ARN = "arn:aws:lambda:us-east-1:123456789012:function:wif-lambda";
    static final String AUDIENCE = "example:tenant-a";

    private WifTestSupport() {
    }

    static KeyPair ecKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp384r1"));
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static KeyPair rsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- JWKS -----------------------------------------------------------------------------------------------

    static String b64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String b64(String text) {
        return b64(text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] unsigned(BigInteger value, int size) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > size) {
            bytes = Arrays.copyOfRange(bytes, bytes.length - size, bytes.length);
        }
        if (bytes.length < size) {
            byte[] padded = new byte[size];
            System.arraycopy(bytes, 0, padded, size - bytes.length, bytes.length);
            bytes = padded;
        }
        return bytes;
    }

    static Map<String, Object> jwk(String kid, PublicKey key) {
        Map<String, Object> jwk = new LinkedHashMap<>();
        if (key instanceof ECPublicKey ec) {
            jwk.put("alg", "ES384");
            jwk.put("crv", "P-384");
            jwk.put("kid", kid);
            jwk.put("kty", "EC");
            jwk.put("use", "sig");
            jwk.put("x", b64(unsigned(ec.getW().getAffineX(), 48)));
            jwk.put("y", b64(unsigned(ec.getW().getAffineY(), 48)));
        } else {
            RSAPublicKey rsa = (RSAPublicKey) key;
            jwk.put("alg", "RS256");
            jwk.put("e", b64(unsigned(rsa.getPublicExponent(), 3)));
            jwk.put("kid", kid);
            jwk.put("kty", "RSA");
            jwk.put("n", b64(unsigned(rsa.getModulus(), 256)));
            jwk.put("use", "sig");
        }
        return jwk;
    }

    static String jwks(Map<String, PublicKey> keys) {
        List<Map<String, Object>> list = keys.entrySet().stream().map(e -> jwk(e.getKey(), e.getValue())).toList();
        try {
            return MAPPER.writeValueAsString(Map.of("keys", list));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- tokens ---------------------------------------------------------------------------------------------

    static Map<String, Object> payload(String issuer) {
        return payload(issuer, NOW);
    }

    /** Default claims, issued at {@code now} (epoch seconds), valid for 120 s. */
    static Map<String, Object> payload(String issuer, long now) {
        Map<String, Object> tags = new LinkedHashMap<>();
        tags.put("tenant", "tenant-a");
        tags.put("app", "project-api-wif");
        Map<String, Object> ns = new LinkedHashMap<>();
        ns.put("aws_account", ACCOUNT);
        ns.put("source_region", "us-east-1");
        ns.put("lambda_source_function_arn", FUNCTION_ARN);
        ns.put("principal_tags", new LinkedHashMap<>(tags));
        ns.put("request_tags", new LinkedHashMap<>(tags));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("aud", List.of(AUDIENCE, "https://tenant-a.example.com"));
        payload.put("sub", "arn:aws:iam::" + ACCOUNT + ":role/wif-lambda-exec");
        payload.put(WifValidator.NS, ns);
        payload.put("iss", issuer);
        payload.put("exp", now + 120);
        payload.put("iat", now);
        payload.put("jti", UUID.randomUUID().toString());
        return payload;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> ns(Map<String, Object> payload) {
        return (Map<String, Object>) payload.get(WifValidator.NS);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> tags(Map<String, Object> payload, String which) {
        return (Map<String, Object>) ns(payload).get(which);
    }

    static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A token signed with the key: ES384 as the raw 96-byte r||s, RS256 as PKCS#1 v1.5. */
    static String mint(String alg, String kid, PrivateKey key, Map<String, Object> payload) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("kid", kid);
        header.put("typ", "JWT");
        header.put("alg", alg);
        return mint(header, key, payload, alg.equals("ES384") ? "SHA384withECDSAinP1363Format" : "SHA256withRSA");
    }

    static String mint(Map<String, Object> header, PrivateKey key, Map<String, Object> payload, String jcaAlgorithm) {
        try {
            String signed = b64(json(header)) + "." + b64(json(payload));
            Signature signature = Signature.getInstance(jcaAlgorithm);
            signature.initSign(key);
            signature.update(signed.getBytes(StandardCharsets.US_ASCII));
            return signed + "." + b64(signature.sign());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String mintUnsigned(Map<String, Object> header, Map<String, Object> payload) {
        return b64(json(header)) + "." + b64(json(payload)) + ".AAAA";
    }

    /** Changes the first character of the signature. */
    static String tamperSignature(String jwt) {
        int dot = jwt.lastIndexOf('.');
        return jwt.substring(0, dot + 1) + (jwt.charAt(dot + 1) == 'A' ? 'B' : 'A') + jwt.substring(dot + 2);
    }

    // ---- clock ----------------------------------------------------------------------------------------------

    static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(long epochSecond) {
            this.now = Instant.ofEpochSecond(epochSecond);
        }

        void set(long epochSecond) {
            this.now = Instant.ofEpochSecond(epochSecond);
        }

        void advance(long seconds) {
            this.now = now.plusSeconds(seconds);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    // ---- stand-in issuer ------------------------------------------------------------------------------------

    /** Serves /.well-known/openid-configuration and /.well-known/jwks.json like the AWS issuer does. */
    static final class Issuer implements AutoCloseable {
        final HttpServer server;
        final String url;
        volatile String jwks = "{\"keys\":[]}";
        volatile String discoveryIssuer;
        volatile String jwksUri;
        volatile int jwksStatus = 200;
        final Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();

        Issuer() throws Exception {
            server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            url = "http://localhost:" + server.getAddress().getPort();
            discoveryIssuer = url;
            jwksUri = url + "/.well-known/jwks.json";
            server.createContext("/.well-known/openid-configuration", exchange -> {
                count("discovery");
                answer(exchange, 200, "public, max-age=86400", json(Map.of("issuer", discoveryIssuer,
                        "jwks_uri", jwksUri, "id_token_signing_alg_values_supported", List.of("RS256", "ES384"))));
            });
            server.createContext("/.well-known/jwks.json", exchange -> {
                count("jwks");
                answer(exchange, jwksStatus, "public, max-age=3600",
                        jwksStatus == 200 ? jwks : "{\"message\":\"Invalid tenant ID\"}");
            });
            server.start();
        }

        private void count(String name) {
            requests.computeIfAbsent(name, k -> new AtomicInteger()).incrementAndGet();
        }

        int requests(String name) {
            return requests.computeIfAbsent(name, k -> new AtomicInteger()).get();
        }

        private static void answer(com.sun.net.httpserver.HttpExchange exchange, int status, String cacheControl,
                                   String body) throws java.io.IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Cache-Control", cacheControl);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
