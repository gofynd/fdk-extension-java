package com.fynd.extension.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fynd.extension.error.FdkTokenCryptoError;
import com.fynd.extension.middleware.FdkConstants;
import com.fynd.extension.model.Extension;
import com.fynd.extension.storage.BaseStorage;
import com.fynd.extension.storage.MemoryStorage;
import com.fynd.extension.storage.MultiLevelStorage;
import com.fynd.extension.storage.RedisStorage;
import com.fynd.extension.storage.SQLiteStorage;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.io.File;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

/**
 * The same checks for every storage class. Memory and SQLite always run. Redis and MultiLevelStorage
 * (Redis + MongoDB) run when a local Redis (6379) and MongoDB (27017) are available and are skipped otherwise.
 */
class SessionStorageEncryptionTest {

    private static final String[] STORAGES = {"memory", "sqlite", "redis", "multilevel"};

    private final List<Runnable> cleanups = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        cleanups.forEach(Runnable::run);
    }

    /** Everything a test needs for one storage class. */
    private class Fixture {
        final BaseStorage storage;
        final Extension extension = new Extension();
        final SessionStorage sessions = new SessionStorage();

        Fixture(BaseStorage storage) {
            this.storage = storage;
            extension.setStorage(storage);
            ReflectionTestUtils.setField(sessions, "extension", extension);
            ReflectionTestUtils.setField(sessions, "objectMapper", new ObjectMapper());
        }

        Fixture withKey(String key) {
            extension.setTokenCrypto(key == null ? null : new TokenCrypto(key));
            return this;
        }

        String raw(String id) {
            return storage.get(id);
        }
    }

    private Fixture open(String name) throws Exception {
        String prefix = "fdkjava" + System.nanoTime();
        switch (name) {
            case "memory":
                return new Fixture(new MemoryStorage(prefix));
            case "sqlite": {
                File file = File.createTempFile("fdk-session", ".db");
                file.deleteOnExit();
                return new Fixture(new SQLiteStorage("jdbc:sqlite:" + file.getAbsolutePath(), prefix));
            }
            case "redis": {
                JedisPool pool = redisOrSkip();
                cleanups.add(() -> deleteRedisKeys(pool, prefix));
                return new Fixture(new RedisStorage(pool, prefix));
            }
            case "multilevel": {
                JedisPool pool = redisOrSkip();
                MongoClient client = mongoOrSkip();
                MongoDatabase db = client.getDatabase("fdk_java_enc_test_" + System.nanoTime());
                cleanups.add(() -> {
                    db.drop();
                    client.close();
                    deleteRedisKeys(pool, prefix);
                });
                return new Fixture(new MultiLevelStorage(pool, db, prefix, Map.of()));
            }
            default:
                throw new IllegalArgumentException(name);
        }
    }

    private JedisPool redisOrSkip() {
        JedisPool pool = new JedisPool("127.0.0.1", 6379);
        try (Jedis jedis = pool.getResource()) {
            jedis.ping();
        } catch (Exception e) {
            pool.close();
            Assumptions.abort("no local Redis on 6379");
        }
        cleanups.add(pool::close);
        return pool;
    }

    private MongoClient mongoOrSkip() {
        MongoClient client = MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new com.mongodb.ConnectionString("mongodb://127.0.0.1:27017"))
                .applyToClusterSettings(b -> b.serverSelectionTimeout(1500, TimeUnit.MILLISECONDS))
                .build());
        try {
            client.listDatabaseNames().first();
        } catch (Exception e) {
            client.close();
            Assumptions.abort("no local MongoDB on 27017");
        }
        return client;
    }

    private static void deleteRedisKeys(JedisPool pool, String prefix) {
        try (Jedis jedis = pool.getResource()) {
            for (String key : jedis.keys(prefix + ":*")) {
                jedis.del(key);
            }
        } catch (Exception ignored) {
            // the pool may be closed already
        }
    }

    private static String newKey() {
        return TokenCryptoTest.newKey();
    }

    private static Session session(String id, String mode) {
        Session s = new Session(id, true);
        s.setCompanyId("1");
        s.setAccessMode(mode);
        s.setExtensionId("EXT");
        s.setAccessToken("ACCESS-" + id);
        if ("offline".equals(mode)) {
            s.setRefreshToken("REFRESH-" + id);
        } else {
            // online sessions expire: this takes the storage's setex path
            s.setExpires(FdkConstants.DATE_FORMAT.get().format(new Date(System.currentTimeMillis() + 3_600_000)));
        }
        return s;
    }

    private static void assertNoPlainText(String raw) {
        assertThat(raw).isNotNull().doesNotContain("ACCESS-").doesNotContain("REFRESH-");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void savesAnOfflineSessionEncryptedAndReadsItBack(String name) throws Exception {
        Fixture f = open(name).withKey(newKey());
        f.sessions.saveSession(session("off-1", "offline"));

        String raw = f.raw("off-1");
        assertNoPlainText(raw);
        assertThat(raw).contains("enc:v1:default:");
        Session read = f.sessions.getSession("off-1");
        assertThat(read.getAccessToken()).isEqualTo("ACCESS-off-1");
        assertThat(read.getRefreshToken()).isEqualTo("REFRESH-off-1");
        assertThat(read.getCompanyId()).isEqualTo("1");
        assertThat(read.getExtensionId()).isEqualTo("EXT");
        assertThat(read.getAccessMode()).isEqualTo("offline");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void savesAnOnlineSessionWithAnExpiryEncrypted(String name) throws Exception {
        Fixture f = open(name).withKey(newKey());
        f.sessions.saveSession(session("on-1", "online"));

        assertNoPlainText(f.raw("on-1"));
        Session read = f.sessions.getSession("on-1");
        assertThat(read.getAccessToken()).isEqualTo("ACCESS-on-1");
        assertThat(read.getRefreshToken()).isNull();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void doesNotChangeTheSessionThatIsSaved(String name) throws Exception {
        Fixture f = open(name).withKey(newKey());
        Session s = session("off-2", "offline");
        f.sessions.saveSession(s);
        assertThat(s.getAccessToken()).isEqualTo("ACCESS-off-2");
        assertThat(s.getRefreshToken()).isEqualTo("REFRESH-off-2");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void writesADifferentCiphertextOnEverySave(String name) throws Exception {
        Fixture f = open(name).withKey(newKey());
        f.sessions.saveSession(session("off-3", "offline"));
        String first = f.raw("off-3");
        f.sessions.saveSession(session("off-3", "offline"));

        assertThat(f.raw("off-3")).isNotEqualTo(first);
        assertThat(f.sessions.getSession("off-3").getAccessToken()).isEqualTo("ACCESS-off-3");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void readsAPlainTextRowSavedBeforeTheOptionAndEncryptsItAtTheNextSave(String name) throws Exception {
        Fixture f = open(name).withKey(null);
        f.sessions.saveSession(session("old-1", "offline")); // saved in plain text, like an existing row
        assertThat(f.raw("old-1")).contains("ACCESS-old-1");

        f.withKey(newKey());
        Session read = f.sessions.getSession("old-1");
        assertThat(read.getAccessToken()).isEqualTo("ACCESS-old-1");
        assertThat(read.getRefreshToken()).isEqualTo("REFRESH-old-1");
        assertThat(f.raw("old-1")).contains("ACCESS-old-1"); // reading does not rewrite

        f.sessions.saveSession(read);
        assertNoPlainText(f.raw("old-1"));
        assertThat(f.sessions.getSession("old-1").getRefreshToken()).isEqualTo("REFRESH-old-1");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void removesTheRowOnDelete(String name) throws Exception {
        Fixture f = open(name).withKey(newKey());
        f.sessions.saveSession(session("del-1", "offline"));
        f.sessions.deleteSession("del-1");

        assertThat(f.sessions.getSession("del-1")).isNull();
        assertThat(f.raw("del-1")).isNull();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void withoutTheOptionPlainTextInPlainTextOut(String name) throws Exception {
        Fixture f = open(name).withKey(null);
        f.sessions.saveSession(session("plain-1", "offline"));

        assertThat(f.raw("plain-1")).contains("ACCESS-plain-1").contains("REFRESH-plain-1");
        assertThat(f.sessions.getSession("plain-1").getAccessToken()).isEqualTo("ACCESS-plain-1");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void refusesToReadAnEncryptedRowWhenTheOptionIsOff(String name) throws Exception {
        Fixture f = open(name).withKey(newKey());
        f.sessions.saveSession(session("lock-1", "offline"));
        f.withKey(null);

        assertThatThrownBy(() -> f.sessions.getSession("lock-1")).isInstanceOf(FdkTokenCryptoError.class)
                                                                 .hasMessageContaining("token_encryption_key");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void refusesToReadAnEncryptedRowWithAnotherKey_andDoesNotLookLikeAMissingSession(String name) throws Exception {
        Fixture f = open(name).withKey(newKey());
        f.sessions.saveSession(session("key-1", "offline"));
        f.withKey(newKey());

        // an exception, not null: callers treat null as "not installed" and would overwrite the row
        assertThatThrownBy(() -> f.sessions.getSession("key-1")).isInstanceOf(FdkTokenCryptoError.class)
                                                               .hasMessageContaining("Failed to decrypt");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void doesNotDecryptARowCopiedUnderAnotherSessionId(String name) throws Exception {
        Fixture f = open(name).withKey(newKey());
        f.sessions.saveSession(session("src-1", "offline"));
        f.storage.set("dst-1", f.raw("src-1"));

        assertThatThrownBy(() -> f.sessions.getSession("dst-1")).isInstanceOf(FdkTokenCryptoError.class)
                                                               .hasMessageContaining("Failed to decrypt");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"memory", "sqlite", "redis", "multilevel"})
    void returnsNullForASessionThatDoesNotExist_orForAnUnreadableRow(String name) throws Exception {
        Fixture f = open(name).withKey(newKey());
        assertThat(f.sessions.getSession("missing")).isNull();

        f.storage.set("junk-1", "this is not json");
        assertThat(f.sessions.getSession("junk-1")).isNull(); // unchanged behaviour for rows that are not sessions
    }

    @Test
    void getSessionFromCompanyDoesNotHideAWrongKey() throws Exception {
        Fixture f = open("memory").withKey(newKey());
        Extension ext = f.extension;
        ext.setExtensionProperties(new com.fynd.extension.model.ExtensionProperties());
        String sid = Session.generateSessionId(false, new com.fynd.extension.model.Option("1", ext.getExtensionProperties().getCluster()));
        Session s = session(sid, "offline");
        f.sessions.saveSession(s);
        f.withKey(newKey());

        assertThatThrownBy(() -> f.sessions.getSessionFromCompany("1")).isInstanceOf(FdkTokenCryptoError.class);
    }

    @Test
    void saveWithAnExplicitExtensionUsesThatExtensionsKey() throws Exception {
        // Extension.getPlatformClient() saves a renewed session this way, with a fresh SessionStorage
        Fixture f = open("memory").withKey(newKey());
        SessionStorage fresh = new SessionStorage();
        fresh.saveSession(session("renew-1", "offline"), f.extension);

        assertNoPlainText(f.raw("renew-1"));
        assertThat(f.sessions.getSession("renew-1").getAccessToken()).isEqualTo("ACCESS-renew-1");
    }
}
