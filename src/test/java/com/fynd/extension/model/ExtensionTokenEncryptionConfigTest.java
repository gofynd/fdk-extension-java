package com.fynd.extension.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fynd.extension.error.FdkInvalidExtensionConfig;
import com.fynd.extension.session.TokenCrypto;
import com.fynd.extension.support.TestKeys;
import com.fynd.extension.storage.MemoryStorage;
import com.fynd.extension.support.FakeFyndServer;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class ExtensionTokenEncryptionConfigTest {

    private Logger extensionLogger;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void captureLogs() {
        extensionLogger = (Logger) LoggerFactory.getLogger(Extension.class);
        logs = new ListAppender<>();
        logs.start();
        extensionLogger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        extensionLogger.detachAppender(logs);
    }

    private static ExtensionProperties props(String key, String cluster) {
        ExtensionProperties p = new ExtensionProperties();
        p.setApiKey("API_KEY");
        p.setApiSecret("API_SECRET");
        p.setBaseUrl("http://ext.test");
        p.setAccessMode("offline");
        p.setCluster(cluster);
        p.setTokenEncryptionKey(key);
        return p;
    }

    private static ExtensionCallback callbacks() {
        return new ExtensionCallback(r -> "auth", r -> "install", r -> "uninstall", r -> "autoInstall");
    }

    private String warnings() {
        return logs.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage)
                        .collect(Collectors.joining("\n"));
    }

    @Test
    void optionNotSet_keepsPlainText_andWarnsAtTheDefaultLogLevel() {
        assertThat(Extension.buildTokenCrypto(props(null, null))).isNull();

        // a WARN is shown by default (Spring Boot logs at INFO and above)
        assertThat(warnings()).contains("token_encryption_key").contains("plain text")
                              .contains("How to encrypt stored tokens");
    }

    @Test
    void validKey_enablesEncryption_withoutAWarning() {
        TokenCrypto crypto = Extension.buildTokenCrypto(props(TestKeys.newKey(), null));

        assertThat(crypto).isNotNull();
        assertThat(warnings()).isEmpty();
    }

    @Test
    void emptyKey_isAnErrorNotAnOptOut() {
        // what an environment variable that is defined but empty gives: must not fall back to plain text
        for (String empty : new String[] {"", "   "}) {
            assertThatThrownBy(() -> Extension.buildTokenCrypto(props(empty, null)))
                    .isInstanceOf(FdkInvalidExtensionConfig.class).hasMessageContaining("token_encryption_key");
        }
    }

    @Test
    void damagedKeys_areRejectedAtStartup() {
        String good = TestKeys.newKey();
        for (String bad : new String[] {"too-short", "\"" + good + "\"", good + "!", good + "=", good.replaceAll("=+$", "")}) {
            assertThatThrownBy(() -> Extension.buildTokenCrypto(props(bad, null)))
                    .as(bad).isInstanceOf(FdkInvalidExtensionConfig.class).hasMessageContaining("token_encryption_key");
        }
    }

    @Test
    void theKeyIsNeverLogged() {
        String key = TestKeys.newKey();
        Extension.buildTokenCrypto(props(key, null));
        try {
            Extension.buildTokenCrypto(props(key + "!", null));
        } catch (FdkInvalidExtensionConfig expected) {
            assertThat(expected.getMessage()).doesNotContain(key);
        }
        assertThat(logs.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.joining()))
                .doesNotContain(key);
    }

    @Test
    void springBindsTheOptionFromTheYamlStyleNames() {
        String key = TestKeys.newKey();
        for (String name : new String[] {"ext.token_encryption_key", "ext.token-encryption-key", "ext.tokenEncryptionKey"}) {
            ExtensionProperties bound = new Binder(new MapConfigurationPropertySource(Map.of(name, key)))
                    .bindOrCreate("ext", Bindable.of(ExtensionProperties.class));
            assertThat(bound.getTokenEncryptionKey()).as(name).isEqualTo(key);
        }
    }

    @Test
    void springGivesNullWhenTheOptionIsAbsent_andEmptyWhenItIsDefinedEmpty() {
        ExtensionProperties absent = new Binder(new MapConfigurationPropertySource(Map.of("ext.api_key", "K")))
                .bindOrCreate("ext", Bindable.of(ExtensionProperties.class));
        assertThat(absent.getTokenEncryptionKey()).isNull();

        ExtensionProperties empty = new Binder(new MapConfigurationPropertySource(Map.of("ext.token_encryption_key", "")))
                .bindOrCreate("ext", Bindable.of(ExtensionProperties.class));
        assertThat(empty.getTokenEncryptionKey()).isEmpty(); // not null: startup then fails
    }

    @Test
    void anUndefinedEnvironmentVariableInTheYamlIsRejectedByTheLibrary() {
        // application.yml: token_encryption_key: ${FDK_TEST_UNDEFINED_VAR}   (the variable does not exist)
        org.springframework.core.env.StandardEnvironment env = new org.springframework.core.env.StandardEnvironment();
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "test", Map.of("ext.token_encryption_key", "${FDK_TEST_UNDEFINED_VAR}")));

        // Spring does not stop the startup: it hands the placeholder text over as the value ...
        ExtensionProperties bound = Binder.get(env).bindOrCreate("ext", Bindable.of(ExtensionProperties.class));
        assertThat(bound.getTokenEncryptionKey()).isEqualTo("${FDK_TEST_UNDEFINED_VAR}");
        // ... so the library has to refuse it, which it does
        assertThatThrownBy(() -> Extension.buildTokenCrypto(bound)).isInstanceOf(FdkInvalidExtensionConfig.class)
                                                                   .hasMessageContaining("token_encryption_key");
    }

    @Test
    void anEmptyDefaultInTheYamlGivesAnEmptyKeyThatTheLibraryRejects() {
        // application.yml: token_encryption_key: ${FDK_TEST_UNDEFINED_VAR:}
        org.springframework.core.env.StandardEnvironment env = new org.springframework.core.env.StandardEnvironment();
        env.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                "test", Map.of("ext.token_encryption_key", "${FDK_TEST_UNDEFINED_VAR:}")));

        ExtensionProperties bound = Binder.get(env).bindOrCreate("ext", Bindable.of(ExtensionProperties.class));

        assertThat(bound.getTokenEncryptionKey()).isEmpty();
        assertThatThrownBy(() -> Extension.buildTokenCrypto(bound)).isInstanceOf(FdkInvalidExtensionConfig.class);
    }

    @Test
    void initializeFailsOnABadKeyBeforeAnyNetworkCall() {
        // the cluster below does not exist: reaching the network would give a different error
        ExtensionProperties p = props("not-a-key", "http://127.0.0.1:1");
        assertThatThrownBy(() -> new Extension().initialize(p, new MemoryStorage("t"), callbacks()))
                .isInstanceOf(FdkInvalidExtensionConfig.class).hasMessageContaining("token_encryption_key");
    }

    @Test
    void initializeKeepsTheCryptoOnTheReturnedExtension() throws Exception {
        try (FakeFyndServer fynd = new FakeFyndServer()) {
            Extension withKey = new Extension().initialize(props(TestKeys.newKey(), fynd.baseUrl()),
                                                           new MemoryStorage("t"), callbacks());
            Extension withoutKey = new Extension().initialize(props(null, fynd.baseUrl()), new MemoryStorage("t"),
                                                              callbacks());

            // the returned object is the Spring bean, so it is the one that must carry the crypto
            assertThat(withKey.getTokenCrypto()).isNotNull();
            assertThat(withoutKey.getTokenCrypto()).isNull();
        }
    }
}
