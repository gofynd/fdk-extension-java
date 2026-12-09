package com.fynd.extension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fynd.extension.support.FakeFyndServer;
import com.fynd.extension.support.FakeFyndServer.Recorded;
import com.sdk.common.model.AccessTokenDto;
import com.sdk.partner.PartnerConfig;
import com.sdk.platform.PlatformConfig;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Checks what the fdk-client-java SDK itself sends and understands, with the SDK version the project is built
 * against (set with fdk-client.version in the pom, or -Dfdk-client.version=... to compare versions).
 * The library depends on exactly these calls.
 */
class SdkCompatibilityTest {

    private static FakeFyndServer fynd;
    private static final String BASIC = "Basic " + Base64.getEncoder()
                                                          .encodeToString("API_KEY:API_SECRET".getBytes(StandardCharsets.UTF_8));

    @BeforeAll
    static void start() throws Exception {
        fynd = new FakeFyndServer();
    }

    @AfterAll
    static void stop() {
        fynd.close();
    }

    @BeforeEach
    void clear() {
        fynd.clear();
    }

    private PlatformConfig platform() {
        return new PlatformConfig("1", "API_KEY", "API_SECRET", fynd.baseUrl(), false);
    }

    private PartnerConfig partner() {
        return new PartnerConfig("7", "API_KEY", "API_SECRET", fynd.baseUrl(), false);
    }

    private static Map<String, String> query(String url) {
        String q = URI.create(url).getRawQuery();
        return Stream.of(q.split("&")).map(p -> p.split("=", 2))
                     .collect(Collectors.toMap(p -> p[0], p -> URLDecoder.decode(p.length > 1 ? p[1] : "", StandardCharsets.UTF_8),
                                               (a, b) -> b));
    }

    private static Recorded only(List<Recorded> requests) {
        assertThat(requests).hasSize(1);
        return requests.get(0);
    }

    @Test
    void platformAuthorizationUrl() {
        String url = platform().getPlatformOauthClient()
                               .getAuthorizationURL(List.of("company/products", "company/orders"), "http://ext.test/fp/auth",
                                                    "state-1", true);

        assertThat(URI.create(url).getPath()).isEqualTo("/service/panel/authentication/v1.0/company/1/oauth/authorize");
        Map<String, String> q = query(url);
        assertThat(q).containsEntry("client_id", "API_KEY").containsEntry("redirect_uri", "http://ext.test/fp/auth")
                     .containsEntry("state", "state-1").containsEntry("response_type", "code");
        assertThat(q.get("scope")).contains("company/products").contains("company/orders");
        assertThat(q.get("access_mode")).isEqualTo("online");
        assertThat(q).containsKeys("x-fp-date", "x-fp-signature");
    }

    @Test
    void platformVerifyCallbackExchangesTheCodeForAnOnlineToken() throws Exception {
        PlatformConfig config = platform();
        config.getPlatformOauthClient().verifyCallback("abc");

        Recorded r = only(fynd.requestsEndingWith("/oauth/token"));
        assertThat(r.method).isEqualTo("POST");
        assertThat(r.path).isEqualTo("/service/panel/authentication/v1.0/company/1/oauth/token");
        assertThat(r.authorization).isEqualTo(BASIC);
        assertThat(r.body).contains("grant_type=authorization_code").contains("code=abc");

        AccessTokenDto token = config.getPlatformOauthClient().getRawToken();
        assertThat(token.getAccessToken()).isEqualTo(FakeFyndServer.ONLINE_ACCESS);
        assertThat(token.getExpiresIn()).isEqualTo(21599L);
        assertThat(token.getRefreshToken()).isNull(); // online tokens have no refresh token
        assertThat(token.getCurrentUser()).containsEntry("id", "user-1");
    }

    @Test
    void platformOfflineTokenExchange() {
        AccessTokenDto token = platform().getPlatformOauthClient().getOfflineAccessToken("company/products,company/orders", "abc");

        Recorded r = only(fynd.requestsEndingWith("/oauth/offline-token"));
        assertThat(r.method).isEqualTo("POST");
        assertThat(r.path).isEqualTo("/service/panel/authentication/v1.0/company/1/oauth/offline-token");
        assertThat(r.authorization).isEqualTo(BASIC);
        Map<String, String> form = query("http://x/?" + r.body);
        assertThat(form).containsEntry("client_id", "API_KEY").containsEntry("client_secret", "API_SECRET")
                        .containsEntry("grant_type", "authorization_code").containsEntry("code", "abc")
                        .containsEntry("scope", "company/products,company/orders");

        assertThat(token.getAccessToken()).isEqualTo(FakeFyndServer.OFFLINE_ACCESS);
        assertThat(token.getRefreshToken()).isEqualTo(FakeFyndServer.OFFLINE_REFRESH);
        assertThat(token.getExpiresIn()).isEqualTo(3599L);
    }

    // The SDK (1.4.13 and 3.36.0 alike) rejects a null scope list. The library therefore has to pass the
    // extension's scopes in /fp/auto_install, /adm/install and /adm/auth (ExtensionFlowTest checks that it does).
    @Test
    void theSdkRejectsNullScopes() {
        assertThatThrownBy(() -> platform().getPlatformOauthClient().getOfflineAccessToken(null, "abc"))
                .hasMessageContaining("null value for key 'scope'");
        assertThatThrownBy(() -> partner().getPartnerOauthClient().getOfflineAccessToken(null, "abc"))
                .hasMessageContaining("null value for key 'scope'");
        assertThatThrownBy(() -> partner().getPartnerOauthClient()
                                          .getAuthorizationURL(null, "http://ext.test/adm/auth", "state-1", true))
                .isInstanceOf(RuntimeException.class);
        assertThat(fynd.requests()).isEmpty(); // none of them got as far as calling the platform
    }

    @Test
    void platformRenewalSendsTheRefreshTokenAndReadsTheNewAccessToken() throws Exception {
        PlatformConfig config = platform();
        AccessTokenDto current = new AccessTokenDto();
        current.setAccessToken("OLD-ACCESS");
        current.setRefreshToken(FakeFyndServer.OFFLINE_REFRESH);
        current.setAccessMode("offline");
        current.setExpiresIn(3599L);
        config.getPlatformOauthClient().setToken(current);
        config.getPlatformOauthClient().setTokenExpiresAt(1L);

        AccessTokenDto renewed = config.getPlatformOauthClient().renewAccesstoken();

        Recorded r = only(fynd.requestsEndingWith("/oauth/token"));
        assertThat(r.path).isEqualTo("/service/panel/authentication/v1.0/company/1/oauth/token");
        assertThat(r.authorization).isEqualTo(BASIC);
        assertThat(r.body).contains("grant_type=refresh_token").contains("refresh_token=" + FakeFyndServer.OFFLINE_REFRESH);
        assertThat(renewed.getAccessToken()).isEqualTo(FakeFyndServer.RENEWED_ACCESS);
        assertThat(renewed.getRefreshToken()).isEqualTo(FakeFyndServer.OFFLINE_REFRESH); // the same one comes back
        assertThat(config.getPlatformOauthClient().getTokenExpiresAt()).isGreaterThan(System.currentTimeMillis());
    }

    @Test
    void partnerExchangesUseTheOrganizationPaths() throws Exception {
        PartnerConfig config = partner();
        config.getPartnerOauthClient().verifyCallback("abc");
        AccessTokenDto online = config.getPartnerOauthClient().getRawToken(); // read before the offline exchange replaces it
        AccessTokenDto offline = config.getPartnerOauthClient().getOfflineAccessToken("company/products", "abc");

        assertThat(fynd.requestsEndingWith("/oauth/token").get(0).path)
                .isEqualTo("/service/panel/authentication/v1.0/organization/7/oauth/token");
        assertThat(fynd.requestsEndingWith("/oauth/offline-token").get(0).path)
                .isEqualTo("/service/panel/authentication/v1.0/organization/7/oauth/offline-token");
        assertThat(online.getAccessToken()).isEqualTo(FakeFyndServer.ONLINE_ACCESS);
        assertThat(offline.getRefreshToken()).isEqualTo(FakeFyndServer.OFFLINE_REFRESH);

        AccessTokenDto current = new AccessTokenDto();
        current.setAccessToken("OLD");
        current.setRefreshToken(FakeFyndServer.OFFLINE_REFRESH);
        current.setExpiresIn(3599L);
        config.getPartnerOauthClient().setToken(current);
        AccessTokenDto renewed = config.getPartnerOauthClient().renewAccesstoken();
        assertThat(renewed.getAccessToken()).isEqualTo(FakeFyndServer.RENEWED_ACCESS);
        assertThat(renewed.getRefreshToken()).isEqualTo(FakeFyndServer.OFFLINE_REFRESH);
    }
}
