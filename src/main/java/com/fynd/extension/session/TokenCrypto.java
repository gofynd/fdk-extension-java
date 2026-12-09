package com.fynd.extension.session;

import static com.fynd.extension.middleware.FdkConstants.ENCRYPTED_VALUE_PREFIX;
import static com.fynd.extension.middleware.FdkConstants.TOKEN_ENCRYPTION_IV_BYTES;
import static com.fynd.extension.middleware.FdkConstants.TOKEN_ENCRYPTION_KEY_ALGORITHM;
import static com.fynd.extension.middleware.FdkConstants.TOKEN_ENCRYPTION_KEY_BYTES;
import static com.fynd.extension.middleware.FdkConstants.TOKEN_ENCRYPTION_KEY_ID;
import static com.fynd.extension.middleware.FdkConstants.TOKEN_ENCRYPTION_OPTION;
import static com.fynd.extension.middleware.FdkConstants.TOKEN_ENCRYPTION_TAG_BYTES;
import static com.fynd.extension.middleware.FdkConstants.TOKEN_ENCRYPTION_TRANSFORMATION;

import com.fynd.extension.error.FdkTokenCryptoError;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM encryption for the credentials stored in a session (access_token, refresh_token).
 * Stored format: {@code enc:v1:<keyId>:<iv>:<authTag>:<ciphertext>} (parts are base64).
 * The session id is bound to the ciphertext (GCM AAD), so a token copied into another row will not decrypt.
 * The format is the same as in the JavaScript library (fdk-extension-javascript).
 */
public final class TokenCrypto {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, SecretKey> keys;
    private final String activeId;

    /**
     * @param key standard base64 of a 32 byte key, as printed by {@code openssl rand -base64 32}
     * @throws IllegalArgumentException if the key is not in exactly that form
     */
    public TokenCrypto(String key) {
        String text = key == null ? "" : key.trim();
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(text);
        } catch (IllegalArgumentException e) {
            throw invalidKey();
        }
        // The decoder is strict about the alphabet but accepts a missing "=". Re-encoding and comparing
        // accepts only the canonical form, so a damaged key is not accepted.
        if (decoded.length != TOKEN_ENCRYPTION_KEY_BYTES || !Base64.getEncoder().encodeToString(decoded).equals(text)) {
            throw invalidKey();
        }
        Map<String, SecretKey> map = new HashMap<>();
        map.put(TOKEN_ENCRYPTION_KEY_ID, new SecretKeySpec(decoded, TOKEN_ENCRYPTION_KEY_ALGORITHM));
        // The key id is saved with every value so more keys can be supported later.
        this.keys = Collections.unmodifiableMap(map);
        this.activeId = TOKEN_ENCRYPTION_KEY_ID;
    }

    private static IllegalArgumentException invalidKey() {
        return new IllegalArgumentException(TOKEN_ENCRYPTION_OPTION + " must be standard base64 of "
                + TOKEN_ENCRYPTION_KEY_BYTES + " bytes, exactly as printed by: openssl rand -base64 "
                + TOKEN_ENCRYPTION_KEY_BYTES);
    }

    public static boolean isEncrypted(String value) {
        return value != null && value.startsWith(ENCRYPTED_VALUE_PREFIX);
    }

    /** Returns the value unchanged when it is empty or already encrypted. */
    public String encryptValue(String value, String aad) {
        if (value == null || value.isEmpty() || isEncrypted(value)) {
            return value;
        }
        if (aad == null) {
            throw new FdkTokenCryptoError("Cannot encrypt a token without a session id");
        }
        try {
            byte[] iv = new byte[TOKEN_ENCRYPTION_IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TOKEN_ENCRYPTION_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(activeId),
                        new GCMParameterSpec(TOKEN_ENCRYPTION_TAG_BYTES * 8, iv));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            byte[] out = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8)); // ciphertext followed by the tag
            int dataLength = out.length - TOKEN_ENCRYPTION_TAG_BYTES;
            byte[] data = Arrays.copyOfRange(out, 0, dataLength);
            byte[] tag = Arrays.copyOfRange(out, dataLength, out.length);
            Base64.Encoder b64 = Base64.getEncoder();
            return ENCRYPTED_VALUE_PREFIX + activeId + ":" + b64.encodeToString(iv) + ":" + b64.encodeToString(tag)
                    + ":" + b64.encodeToString(data);
        } catch (GeneralSecurityException e) {
            throw new FdkTokenCryptoError("Failed to encrypt token", e);
        }
    }

    /** Returns values that were never encrypted as they are (rows saved before the option was enabled). */
    public String decryptValue(String value, String aad) {
        if (!isEncrypted(value)) {
            return value;
        }
        String[] parts = value.substring(ENCRYPTED_VALUE_PREFIX.length()).split(":", -1);
        if (parts.length != 4) {
            throw decryptFailed(null);
        }
        SecretKey key = keys.get(parts[0]);
        if (key == null) {
            throw new FdkTokenCryptoError("Stored token was encrypted with unknown key id \"" + parts[0] + "\"");
        }
        try {
            byte[] iv = Base64.getDecoder().decode(parts[1]);
            byte[] tag = Base64.getDecoder().decode(parts[2]);
            byte[] data = Base64.getDecoder().decode(parts[3]);
            // a shortened tag is much easier to forge, so anything but the full length is refused
            if (iv.length != TOKEN_ENCRYPTION_IV_BYTES || tag.length != TOKEN_ENCRYPTION_TAG_BYTES || aad == null) {
                throw decryptFailed(null);
            }
            byte[] in = new byte[data.length + tag.length];
            System.arraycopy(data, 0, in, 0, data.length);
            System.arraycopy(tag, 0, in, data.length, tag.length);
            Cipher cipher = Cipher.getInstance(TOKEN_ENCRYPTION_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TOKEN_ENCRYPTION_TAG_BYTES * 8, iv));
            cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(in), StandardCharsets.UTF_8);
        } catch (FdkTokenCryptoError e) {
            throw e;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw decryptFailed(e);
        }
    }

    private static FdkTokenCryptoError decryptFailed(Throwable cause) {
        return new FdkTokenCryptoError("Failed to decrypt stored token: wrong key or data was modified", cause);
    }

    /** Returns a copy of the session with access_token and refresh_token encrypted. The session itself is not changed. */
    public Session protect(Session session) {
        Session copy = Session.cloneSession(session.getId(), session, session.isNew());
        copy.setAccessToken(encryptValue(session.getAccessToken(), session.getId()));
        copy.setRefreshToken(encryptValue(session.getRefreshToken(), session.getId()));
        return copy;
    }

    /** Returns a copy of the stored session with access_token and refresh_token decrypted. */
    public Session reveal(Session stored, String sessionId) {
        Session copy = Session.cloneSession(sessionId, stored, stored.isNew());
        copy.setAccessToken(decryptValue(stored.getAccessToken(), sessionId));
        copy.setRefreshToken(decryptValue(stored.getRefreshToken(), sessionId));
        return copy;
    }

    /** Throws if the stored session holds encrypted tokens but no key is configured. */
    public static void assertNotEncrypted(Session stored) {
        if (isEncrypted(stored.getAccessToken()) || isEncrypted(stored.getRefreshToken())) {
            throw new FdkTokenCryptoError("Stored session tokens are encrypted but \"" + TOKEN_ENCRYPTION_OPTION
                                                  + "\" is not configured");
        }
    }
}
