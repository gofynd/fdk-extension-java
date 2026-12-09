package com.fynd.extension.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fynd.extension.error.FdkTokenCryptoError;
import com.fynd.extension.middleware.FdkConstants;
import com.fynd.extension.model.Extension;
import com.fynd.extension.model.Option;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Date;

@Component
@Slf4j
public class SessionStorage {

    @Autowired
    Extension extension;

    @Autowired
    ObjectMapper objectMapper;

    private void storeSession(Session session, Extension extension) {
        try {
            // With a token_encryption_key the tokens are encrypted on a copy: the session in memory is not changed.
            // If encryption fails nothing is saved: the tokens are never stored in plain text as a fallback.
            TokenCrypto crypto = extension.getTokenCrypto();
            String json = objectMapper.writeValueAsString(crypto == null ? session : crypto.protect(session));
            if (!StringUtils.isEmpty(session.getExpires())) {
                int ttl = (int) (new Date().getTime() - FdkConstants.DATE_FORMAT.get()
                                                                                .parse(session.getExpires())
                                                                                .getTime()) / 1000;
                ttl = Math.abs(Math.round(Math.min(ttl, 0)));
                extension.getStorage()
                         .setex(session.getId(), ttl, json);
                log.debug("Saving session Id {} with ttl {}", session.getId(), ttl);
                log.debug("Saving session in storeSession() with ttl: {}", session);
            } else {
                extension.getStorage()
                         .set(session.getId(), json);
                log.debug("Saving session Id {} without ttl ", session.getId());
                log.debug("Saving session in storeSession() without ttl: {}", session);
            }
        } catch (Exception e) {
            log.error("Error in saving session", e);
        }
    }

    public void saveSession(Session session) {
        storeSession(session, extension);
    }

    public void saveSession(Session session, Extension extension) {
        objectMapper = new ObjectMapper();
        storeSession(session, extension);
    }

    public Session getSessionFromCompany(String companyId) {
        try {
            String sid = Session.generateSessionId(false, new Option(companyId, extension.getExtensionProperties()
                                                                            .getCluster()));
            return getSession(sid);
        } catch (FdkTokenCryptoError e) {
            throw e; // an unreadable (wrong key) session must not look like "no session"
        } catch (Exception e) {
            log.error("Exception in getting session for company ID : {}", companyId, e);
            return null;
        }
    }

    public Session getSession(String sessionId) {
        log.debug("Retrieving session for Session ID : {}", sessionId);
        var sessionStr = extension.getStorage()
                                  .get(sessionId);
        Session session = null;
        if (!StringUtils.isEmpty(sessionStr)) {
            Session stored = null;
            try {
                stored = objectMapper.readValue(sessionStr, Session.class);
            } catch (Exception e) {
                log.error("Exception in reading Session from Storage : ", e);
            }
            if (stored != null) {
                // Decryption errors are NOT caught here: callers treat a missing session as "not installed yet"
                // and would overwrite a row that is only unreadable (wrong key). They must fail instead.
                TokenCrypto crypto = extension.getTokenCrypto();
                if (crypto != null) {
                    // rows saved before the option was enabled are returned as they are
                    stored = crypto.reveal(stored, sessionId);
                } else {
                    TokenCrypto.assertNotEncrypted(stored);
                }
                session = Session.cloneSession(sessionId, stored, false);
            }
        }
        return session;
    }

    public Object deleteSession(String sessionId) {
        log.debug("Deleting session for Session ID in deleteSession() : {}", sessionId);
        return extension.getStorage()
                        .del(sessionId);
    }
}
