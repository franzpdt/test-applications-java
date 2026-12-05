package com.example.projectapi.wif;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Base64;
import java.util.Map;

/** Decodes the header and payload of a JWT. No signature check: that is the receiving service's job. */
final class Jwt {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Jwt() {
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> header(String jwt) throws Exception {
        return MAPPER.readValue(Base64.getUrlDecoder().decode(jwt.split("\\.")[0]), Map.class);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> claims(String jwt) throws Exception {
        return MAPPER.readValue(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), Map.class);
    }

    /** The {@code exp} claim in epoch seconds. */
    static long expiresAt(String jwt) throws Exception {
        return ((Number) claims(jwt).get("exp")).longValue();
    }
}
