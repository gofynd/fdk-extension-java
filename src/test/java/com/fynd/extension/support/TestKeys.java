package com.fynd.extension.support;

import java.security.SecureRandom;
import java.util.Base64;

public final class TestKeys {

    private static final SecureRandom RANDOM = new SecureRandom();

    private TestKeys() {
    }

    /** A fresh token_encryption_key, in the form `openssl rand -base64 32` prints. */
    public static String newKey() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
