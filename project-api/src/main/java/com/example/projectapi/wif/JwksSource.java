package com.example.projectapi.wif;

import java.io.IOException;
import java.security.PublicKey;

/** Where the validator gets the issuer's public keys. */
public interface JwksSource {

    /**
     * A public key of the issuer.
     *
     * @param kid  key ID from the JWKS
     * @param kty  {@code EC} or {@code RSA}
     * @param crv  curve of an EC key, else null
     * @param bits RSA modulus size, else the EC field size
     */
    record Jwk(String kid, String kty, String crv, int bits, PublicKey key) {
    }

    /** The key with this {@code kid}, or null if the issuer has none; may refetch the key set. */
    Jwk key(String kid) throws IOException;
}
