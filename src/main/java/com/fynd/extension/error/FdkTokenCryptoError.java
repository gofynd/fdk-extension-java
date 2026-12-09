package com.fynd.extension.error;

/**
 * Thrown when a stored session token cannot be decrypted (wrong key, modified data, bad format)
 * or when encrypted tokens are found but no token_encryption_key is configured.
 * It is never swallowed: the library must not fall back to using the stored value.
 */
public class FdkTokenCryptoError extends RuntimeException {

    public FdkTokenCryptoError(String message) {
        super(message);
    }

    public FdkTokenCryptoError(String message, Throwable cause) {
        super(message, cause);
    }
}
