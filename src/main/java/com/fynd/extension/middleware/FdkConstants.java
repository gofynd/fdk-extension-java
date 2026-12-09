package com.fynd.extension.middleware;

import java.text.SimpleDateFormat;

public class FdkConstants {

    public static final String SESSION_COOKIE_NAME = "ext_session";
    public static final String ADMIN_SESSION_COOKIE_NAME = "ext_adm_session";

    // Token encryption (see session/TokenCrypto.java)
    public static final String TOKEN_ENCRYPTION_OPTION = "token_encryption_key"; // ext.token_encryption_key
    public static final String TOKEN_ENCRYPTION_TRANSFORMATION = "AES/GCM/NoPadding";
    public static final String TOKEN_ENCRYPTION_KEY_ALGORITHM = "AES";
    public static final int TOKEN_ENCRYPTION_KEY_BYTES = 32;
    public static final int TOKEN_ENCRYPTION_IV_BYTES = 12;
    public static final int TOKEN_ENCRYPTION_TAG_BYTES = 16; // GCM authentication tag, always checked at full length
    public static final String TOKEN_ENCRYPTION_KEY_ID = "default"; // saved with every value so more keys can be supported later
    public static final String ENCRYPTED_VALUE_PREFIX = "enc:v1:";


    public static final ThreadLocal<SimpleDateFormat> DATE_FORMAT = new ThreadLocal<SimpleDateFormat>() {
        @Override
        protected SimpleDateFormat initialValue() {
            return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX");
        }
    };
}
