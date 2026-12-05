package com.example.projectapi.wif;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;

/** Turns a JWK (RFC 7517) of type EC (P-384) or RSA into a JDK public key. */
final class JwkKeys {

    private JwkKeys() {
    }

    /** The key, or null for a type that is not supported. */
    static JwksSource.Jwk parse(JsonNode jwk) throws Exception {
        String kty = jwk.path("kty").asText("");
        String kid = jwk.path("kid").asText("");
        if (kty.equals("EC") && jwk.path("crv").asText("").equals("P-384")) {
            AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
            params.init(new ECGenParameterSpec("secp384r1"));
            ECParameterSpec spec = params.getParameterSpec(ECParameterSpec.class);
            ECPoint point = new ECPoint(integer(jwk, "x"), integer(jwk, "y"));
            return new JwksSource.Jwk(kid, "EC", "P-384", 384,
                    KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, spec)));
        }
        if (kty.equals("RSA")) {
            BigInteger modulus = integer(jwk, "n");
            return new JwksSource.Jwk(kid, "RSA", null, modulus.bitLength(),
                    KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, integer(jwk, "e"))));
        }
        return null;
    }

    private static BigInteger integer(JsonNode jwk, String field) {
        return new BigInteger(1, Base64.getUrlDecoder().decode(jwk.path(field).asText()));
    }
}
