package com.fynd.extension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fynd.extension.controllers.BasePartnerController;
import com.fynd.extension.controllers.BasePlatformController;
import com.fynd.extension.controllers.ExtensionADMController;
import com.fynd.extension.controllers.ExtensionController;
import com.fynd.extension.middleware.ControllerInterceptor;
import com.fynd.extension.middleware.PartnerSessionInterceptor;
import com.fynd.extension.middleware.SessionInterceptor;
import com.fynd.extension.model.Extension;
import com.fynd.extension.model.ExtensionCallback;
import com.fynd.extension.model.ExtensionProperties;
import com.fynd.extension.model.Option;
import com.fynd.extension.service.ExtensionService;
import com.fynd.extension.session.Session;
import com.fynd.extension.session.SessionStorage;
import com.fynd.extension.storage.BaseStorage;
import com.fynd.extension.support.FakeFyndServer;
import com.fynd.extension.support.TestKeys;
import com.sdk.partner.PartnerClient;
import com.sdk.platform.PlatformClient;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.commons.codec.binary.Hex;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * The real install / auth / auto install / uninstall routes, the real SDK and the real session code, against a
 * local fake of the Fynd platform. Checks what ends up in storage and that the library still works with it.
 */
class ExtensionFlowTest {

    private static FakeFyndServer fynd;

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

    // ---------------------------------------------------------------- test application

    /** A platform API route of an extension: returns the access token the library found for the cookie's session. */
    @RestController
    static class PlatformApi extends BasePlatformController {
        @GetMapping("/api/token")
        String token(HttpServletRequest request) {
            return ((Session) request.getAttribute("fdkSession")).getAccessToken();
        }
    }

    @RestController
    static class PartnerApi extends BasePartnerController {
        @GetMapping("/papi/token")
        String token(HttpServletRequest request) {
            return ((Session) request.getAttribute("fdkSession")).getAccessToken();
        }
    }

    /** Keeps every row as a string, so tests can read exactly what was stored. */
    static class RecordingStorage extends BaseStorage {
        final Map<String, String> rows = new LinkedHashMap<>();

        RecordingStorage() {
            super(null);
        }

        @Override
        public String get(String key) {
            return rows.get(key);
        }

        @Override
        public String set(String key, String value) {
            return rows.put(key, value);
        }

        @Override
        public String setex(String key, int ttl, String value) {
            return rows.put(key, value);
        }

        @Override
        public Object del(String key) {
            return rows.remove(key);
        }

        String dump() {
            return String.join("\n", rows.values());
        }
    }

    /** One running extension: the library wired the way Spring would wire it. */
    static class Rig {
        final RecordingStorage storage;
        final Extension ext;
        final SessionStorage sessions = new SessionStorage();
        final ExtensionService service = new ExtensionService();
        final MockMvc mvc;
        final String cluster;

        Rig(String accessMode, String key, RecordingStorage existing) throws Exception {
            storage = existing != null ? existing : new RecordingStorage();
            ExtensionProperties props = new ExtensionProperties();
            props.setApiKey("API_KEY");
            props.setApiSecret("API_SECRET");
            props.setBaseUrl("http://ext.test");
            props.setCluster(fynd.baseUrl());
            props.setAccessMode(accessMode);
            props.setTokenEncryptionKey(key);
            ExtensionCallback callbacks = new ExtensionCallback(r -> "http://ext.test/company", r -> "install",
                                                                r -> "uninstall", r -> "autoInstall");
            ext = new Extension().initialize(props, storage, callbacks);
            ReflectionTestUtils.setField(ext, "buildVersion", "test");
            cluster = props.getCluster();

            ObjectMapper mapper = new ObjectMapper();
            ReflectionTestUtils.setField(sessions, "extension", ext);
            ReflectionTestUtils.setField(sessions, "objectMapper", mapper);
            ReflectionTestUtils.setField(service, "ext", ext);
            ReflectionTestUtils.setField(service, "sessionStorage", sessions);

            ExtensionController controller = new ExtensionController();
            ReflectionTestUtils.setField(controller, "ext", ext);
            ReflectionTestUtils.setField(controller, "sessionStorage", sessions);
            ExtensionADMController admController = new ExtensionADMController();
            ReflectionTestUtils.setField(admController, "ext", ext);
            ReflectionTestUtils.setField(admController, "sessionStorage", sessions);

            SessionInterceptor sessionInterceptor = new SessionInterceptor();
            ReflectionTestUtils.setField(sessionInterceptor, "sessionStorage", sessions);
            PartnerSessionInterceptor partnerInterceptor = new PartnerSessionInterceptor();
            ReflectionTestUtils.setField(partnerInterceptor, "sessionStorage", sessions);
            ControllerInterceptor interceptor = new ControllerInterceptor();
            ReflectionTestUtils.setField(interceptor, "extension", ext);
            ReflectionTestUtils.setField(interceptor, "objectMapper", mapper);
            ReflectionTestUtils.setField(interceptor, "sessionInterceptor", sessionInterceptor);
            ReflectionTestUtils.setField(interceptor, "partnerSessionInterceptor", partnerInterceptor);

            mvc = MockMvcBuilders.standaloneSetup(controller, admController, new PlatformApi(), new PartnerApi())
                                 .addInterceptors(interceptor).build();
        }

        String offlineId(String id) throws Exception {
            return Session.generateSessionId(false, new Option(id, cluster));
        }
    }

    /** A browser's session: cookie name and value, and the HTTP status of the auth step. */
    static class Launch {
        String cookieName;
        String cookieValue;
        int authStatus;
        String authBody;
    }

    private Launch launchCompany(Rig rig, String companyId) throws Exception {
        MvcResult install = rig.mvc.perform(get("/fp/install").param("company_id", companyId)).andReturn();
        assertThat(install.getResponse().getStatus()).isEqualTo(307);
        String[] cookie = install.getResponse().getHeader("Set-Cookie").split(";")[0].split("=", 2);
        String state = UriComponentsBuilder.fromUri(URI.create(install.getResponse().getHeader("Location"))).build()
                                           .getQueryParams().getFirst("state");
        MvcResult auth = rig.mvc.perform(get("/fp/auth").param("company_id", companyId).param("code", "abc")
                                                 .param("state", state).cookie(new Cookie(cookie[0], cookie[1]))).andReturn();
        Launch launch = new Launch();
        launch.cookieName = cookie[0];
        launch.cookieValue = cookie[1];
        launch.authStatus = auth.getResponse().getStatus();
        launch.authBody = auth.getResponse().getContentAsString();
        return launch;
    }

    private Launch launchPartner(Rig rig, String organizationId) throws Exception {
        MvcResult install = rig.mvc.perform(get("/adm/install").param("organization_id", organizationId)).andReturn();
        assertThat(install.getResponse().getStatus()).as("partner install: " + install.getResponse().getContentAsString())
                                                    .isEqualTo(307);
        String[] cookie = install.getResponse().getHeader("Set-Cookie").split(";")[0].split("=", 2);
        String state = UriComponentsBuilder.fromUri(URI.create(install.getResponse().getHeader("Location"))).build()
                                           .getQueryParams().getFirst("state");
        MvcResult auth = rig.mvc.perform(get("/adm/auth").param("organization_id", organizationId).param("code", "abc")
                                                 .param("state", state).cookie(new Cookie(cookie[0], cookie[1]))).andReturn();
        Launch launch = new Launch();
        launch.cookieName = cookie[0];
        launch.cookieValue = cookie[1];
        launch.authStatus = auth.getResponse().getStatus();
        launch.authBody = auth.getResponse().getContentAsString();
        return launch;
    }

    private static final String[] PLAIN = {FakeFyndServer.ONLINE_ACCESS, FakeFyndServer.OFFLINE_ACCESS,
            FakeFyndServer.OFFLINE_REFRESH, FakeFyndServer.RENEWED_ACCESS};

    private static void assertNoPlainTokens(String dump) {
        for (String plain : PLAIN) {
            assertThat(dump).doesNotContain(plain);
        }
    }

    private static Map<String, Object> row(RecordingStorage storage, String id) throws Exception {
        return new ObjectMapper().readValue(storage.rows.get(id), Map.class);
    }

    // /fp/uninstall now requires the same x-fp-signature the platform sends in production, computed
    // over the exact body it posts: {client_id, company_id, cluster}. Both helpers build their
    // string from the same values, so the body sent and the signature sent always match.
    private static String uninstallBody(String cluster, String companyId) {
        return "{\"client_id\":\"API_KEY\",\"company_id\":\"" + companyId + "\",\"cluster\":\"" + cluster + "\"}";
    }

    private static String signUninstall(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("API_SECRET".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Hex.encodeHexString(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    // ---------------------------------------------------------------- platform extensions

    @Test
    void offlineMode_onlineAndOfflineRowsAreBothEncrypted() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);

        Launch launch = launchCompany(rig, "1");

        assertThat(launch.authStatus).as(launch.authBody).isEqualTo(307);
        assertThat(rig.storage.rows).hasSize(2); // the online row (uuid) and the offline row (hash)
        assertNoPlainTokens(rig.storage.dump());
        Map<String, Object> online = row(rig.storage, launch.cookieValue);
        Map<String, Object> offline = row(rig.storage, rig.offlineId("1"));
        assertThat((String) online.get("access_token")).startsWith("enc:v1:");
        assertThat((String) offline.get("access_token")).startsWith("enc:v1:");
        assertThat((String) offline.get("refresh_token")).startsWith("enc:v1:");
        assertThat(offline.get("access_mode")).isEqualTo("offline");
        assertThat(offline.get("company_id")).isEqualTo("1"); // the other fields stay readable
    }

    @Test
    void offlineMode_theLibrarySendsTheScopesWhereItUsedToSendNone() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);
        launchCompany(rig, "1");
        fynd.clear();

        MvcResult autoInstall = rig.mvc.perform(post("/fp/auto_install").contentType(MediaType.APPLICATION_JSON)
                                                    .content("{\"company_id\":\"1\",\"code\":\"abc\"}")).andReturn();

        assertThat(autoInstall.getResponse().getStatus()).as(autoInstall.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(fynd.requestsEndingWith("/oauth/offline-token").get(0).body).contains("scope=company%2Fproducts");
    }

    @Test
    void offlineMode_backgroundClientRenewsWithTheDecryptedRefreshTokenAndSavesEncrypted() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);
        launchCompany(rig, "1");
        String offlineId = rig.offlineId("1");
        String before = rig.storage.rows.get(offlineId);
        // make the stored access token look expired, keeping the row encrypted as it is
        ObjectNode node = (ObjectNode) new ObjectMapper().readTree(before);
        node.put("access_token_validity", 1L);
        rig.storage.rows.put(offlineId, node.toString());
        fynd.clear();

        PlatformClient client = rig.service.getPlatformClient("1");

        assertThat(client).isNotNull();
        // the library decrypted the stored refresh token and sent it to Fynd
        assertThat(fynd.requestsEndingWith("/oauth/token").get(0).body)
                .contains("grant_type=refresh_token").contains("refresh_token=" + FakeFyndServer.OFFLINE_REFRESH);
        // the renewed tokens were saved encrypted
        String after = rig.storage.rows.get(offlineId);
        assertNoPlainTokens(after);
        assertThat(after).isNotEqualTo(before);
        Session reread = rig.sessions.getSession(offlineId);
        assertThat(reread.getAccessToken()).isEqualTo(FakeFyndServer.RENEWED_ACCESS);
        assertThat(reread.getRefreshToken()).isEqualTo(FakeFyndServer.OFFLINE_REFRESH); // the same refresh token
        assertThat(reread.getAccessMode()).isEqualTo("offline"); // not lost on renewal
    }

    @Test
    void offlineMode_aValidTokenIsNotRenewedAndTheRowIsNotRewritten() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);
        launchCompany(rig, "1");
        String before = rig.storage.rows.get(rig.offlineId("1"));
        fynd.clear();

        assertThat(rig.service.getPlatformClient("1")).isNotNull();

        assertThat(fynd.requestsEndingWith("/oauth/token")).isEmpty();
        assertThat(rig.storage.rows.get(rig.offlineId("1"))).isEqualTo(before);
    }

    @Test
    void onlineMode_onlyTheOnlineRowExists_andItIsEncrypted() throws Exception {
        Rig rig = new Rig("online", TestKeys.newKey(), null);

        Launch launch = launchCompany(rig, "1");

        assertThat(launch.authStatus).as(launch.authBody).isEqualTo(307);
        assertThat(rig.storage.rows).hasSize(1);
        assertNoPlainTokens(rig.storage.dump());
        assertThat((String) row(rig.storage, launch.cookieValue).get("access_token")).startsWith("enc:v1:");
    }

    @Test
    void anApiRouteBehindTheSessionCookieGetsTheDecryptedToken() throws Exception {
        Rig rig = new Rig("online", TestKeys.newKey(), null);
        Launch launch = launchCompany(rig, "1");

        MvcResult ok = rig.mvc.perform(get("/api/token").param("company_id", "1")
                                               .cookie(new Cookie(launch.cookieName, launch.cookieValue))).andReturn();
        MvcResult unknown = rig.mvc.perform(get("/api/token").param("company_id", "1")
                                                    .cookie(new Cookie(launch.cookieName, "no-such-session"))).andReturn();

        assertThat(ok.getResponse().getContentAsString()).isEqualTo(FakeFyndServer.ONLINE_ACCESS);
        // an unknown session gets no token. (The status is 500 rather than 401: ControllerInterceptor turns the
        // 401 of the session check into a 500. That is existing behaviour, not part of the encryption.)
        assertThat(unknown.getResponse().getStatus()).isNotEqualTo(200);
        assertThat(unknown.getResponse().getContentAsString()).doesNotContain(FakeFyndServer.ONLINE_ACCESS);
        assertNoPlainTokens(rig.storage.dump());
    }

    @Test
    void autoInstall_theOfflineRowIsEncrypted() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);

        MvcResult res = rig.mvc.perform(post("/fp/auto_install").contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"company_id\":\"1\",\"code\":\"abc\"}")).andReturn();

        assertThat(res.getResponse().getStatus()).as(res.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(rig.storage.rows).hasSize(1);
        assertNoPlainTokens(rig.storage.dump());
        assertThat((String) row(rig.storage, rig.offlineId("1")).get("refresh_token")).startsWith("enc:v1:");
        assertThat(rig.service.getPlatformClient("1")).isNotNull();
    }

    @Test
    void uninstall_deletesTheEncryptedOfflineRow() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);
        launchCompany(rig, "1");
        assertThat(rig.storage.rows).containsKey(rig.offlineId("1"));

        String body = uninstallBody(rig.cluster, "1");
        MvcResult res = rig.mvc.perform(post("/fp/uninstall").contentType(MediaType.APPLICATION_JSON)
                                            .header("x-fp-signature", signUninstall(body))
                                            .content(body)).andReturn();

        assertThat(res.getResponse().getStatus()).as(res.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(rig.storage.rows).doesNotContainKey(rig.offlineId("1"));
    }

    @Test
    void upgrade_plainRowsStillWork_andAreEncryptedAtTheNextInstall() throws Exception {
        // 1. an extension running without the option stores plain text
        Rig plainRig = new Rig("offline", null, null);
        launchCompany(plainRig, "1");
        String offlineId = plainRig.offlineId("1");
        assertThat(plainRig.storage.rows.get(offlineId)).contains(FakeFyndServer.OFFLINE_ACCESS)
                                                        .contains(FakeFyndServer.OFFLINE_REFRESH);

        // 2. same data, the owner sets the key and restarts
        Rig rig = new Rig("offline", TestKeys.newKey(), plainRig.storage);
        assertThat(rig.service.getPlatformClient("1")).isNotNull(); // the old row is readable
        assertThat(rig.sessions.getSession(offlineId).getRefreshToken()).isEqualTo(FakeFyndServer.OFFLINE_REFRESH);
        assertThat(rig.storage.rows.get(offlineId)).contains(FakeFyndServer.OFFLINE_ACCESS); // reading rewrites nothing

        // 3. the next save (here: an install) writes it encrypted
        MvcResult res = rig.mvc.perform(post("/fp/auto_install").contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"company_id\":\"1\",\"code\":\"abc\"}")).andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        assertThat(rig.storage.rows.get(offlineId)).doesNotContain(FakeFyndServer.OFFLINE_ACCESS)
                                                   .doesNotContain(FakeFyndServer.OFFLINE_REFRESH)
                                                   .contains("enc:v1:");
        assertThat(rig.sessions.getSession(offlineId).getAccessToken()).isEqualTo(FakeFyndServer.OFFLINE_ACCESS);
    }

    @Test
    void wrongKey_installFailsClosedAndDoesNotOverwriteTheRow_untilItIsDeleted() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);
        launchCompany(rig, "1");
        String offlineId = rig.offlineId("1");
        String stored = rig.storage.rows.get(offlineId);

        // the app now runs with another key
        Rig wrong = new Rig("offline", TestKeys.newKey(), rig.storage);
        MvcResult blocked = wrong.mvc.perform(post("/fp/auto_install").contentType(MediaType.APPLICATION_JSON)
                                                  .content("{\"company_id\":\"1\",\"code\":\"abc\"}")).andReturn();

        // background work gets no client (and never uses the unreadable value)
        assertThat(wrong.service.getPlatformClient("1")).isNull();

        // an exception, not a silent "no session": the row would otherwise be replaced with one the old key cannot read
        assertThat(blocked.getResponse().getStatus()).isEqualTo(500);
        assertThat(blocked.getResponse().getContentAsString()).contains("Failed to decrypt");
        assertThat(rig.storage.rows.get(offlineId)).isEqualTo(stored);

        // uninstall removes the unreadable row anyway: the way out
        String uninstallReqBody = uninstallBody(wrong.cluster, "1");
        MvcResult uninstall = wrong.mvc.perform(post("/fp/uninstall").contentType(MediaType.APPLICATION_JSON)
                                                    .header("x-fp-signature", signUninstall(uninstallReqBody))
                                                    .content(uninstallReqBody)).andReturn();
        assertThat(uninstall.getResponse().getStatus()).as(uninstall.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(rig.storage.rows).doesNotContainKey(offlineId);
        MvcResult recovered = wrong.mvc.perform(post("/fp/auto_install").contentType(MediaType.APPLICATION_JSON)
                                                    .content("{\"company_id\":\"1\",\"code\":\"abc\"}")).andReturn();
        assertThat(recovered.getResponse().getStatus()).isEqualTo(200);
        assertThat(wrong.sessions.getSession(offlineId).getRefreshToken()).isEqualTo(FakeFyndServer.OFFLINE_REFRESH);
    }

    @Test
    void encryptedRowsButNoKey_failsClosed() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);
        launchCompany(rig, "1");

        Rig noKey = new Rig("offline", null, rig.storage);
        MvcResult res = noKey.mvc.perform(post("/fp/auto_install").contentType(MediaType.APPLICATION_JSON)
                                              .content("{\"company_id\":\"1\",\"code\":\"abc\"}")).andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(500);
        assertThat(res.getResponse().getContentAsString()).contains("token_encryption_key");
    }

    @Test
    void withoutTheOption_tokensAreStoredInPlainText_asBefore() throws Exception {
        Rig rig = new Rig("offline", null, null);

        launchCompany(rig, "1");

        assertThat(rig.storage.dump()).contains(FakeFyndServer.ONLINE_ACCESS).contains(FakeFyndServer.OFFLINE_ACCESS)
                                      .contains(FakeFyndServer.OFFLINE_REFRESH);
        assertThat(rig.storage.dump()).doesNotContain("enc:v1:");
    }

    // ---------------------------------------------------------------- partner extensions

    @Test
    void partnerOffline_rowsAreEncrypted_andTheBackgroundClientWorks() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);

        Launch launch = launchPartner(rig, "7");

        assertThat(launch.authStatus).as(launch.authBody).isEqualTo(307);
        assertThat(rig.storage.rows).hasSize(2);
        assertNoPlainTokens(rig.storage.dump());
        Map<String, Object> offline = row(rig.storage, rig.offlineId("7"));
        assertThat((String) offline.get("access_token")).startsWith("enc:v1:");
        assertThat((String) offline.get("refresh_token")).startsWith("enc:v1:");
        assertThat(offline.get("organization_id")).isEqualTo("7");

        PartnerClient client = rig.service.getPartnerClient("7");
        assertThat(client).isNotNull();
    }

    @Test
    void partnerOnline_anApiRouteGetsTheDecryptedToken() throws Exception {
        Rig rig = new Rig("online", TestKeys.newKey(), null);

        Launch launch = launchPartner(rig, "7");

        assertThat(launch.authStatus).as(launch.authBody).isEqualTo(307);
        assertThat(rig.storage.rows).hasSize(1);
        assertNoPlainTokens(rig.storage.dump());
        MvcResult res = rig.mvc.perform(get("/papi/token").cookie(new Cookie(launch.cookieName, launch.cookieValue)))
                               .andReturn();
        assertThat(res.getResponse().getContentAsString()).isEqualTo(FakeFyndServer.ONLINE_ACCESS);
    }

    @Test
    void partnerOffline_renewalSavesEncrypted() throws Exception {
        Rig rig = new Rig("offline", TestKeys.newKey(), null);
        launchPartner(rig, "7");
        String offlineId = rig.offlineId("7");
        ObjectNode node = (ObjectNode) new ObjectMapper().readTree(rig.storage.rows.get(offlineId));
        node.put("access_token_validity", 1L);
        rig.storage.rows.put(offlineId, node.toString());
        fynd.clear();

        assertThat(rig.service.getPartnerClient("7")).isNotNull();

        assertThat(fynd.requestsEndingWith("/oauth/token").get(0).body).contains("refresh_token=" + FakeFyndServer.OFFLINE_REFRESH);
        assertNoPlainTokens(rig.storage.rows.get(offlineId));
        assertThat(rig.sessions.getSession(offlineId).getAccessToken()).isEqualTo(FakeFyndServer.RENEWED_ACCESS);
    }

    // ---------------------------------------------------------------- session gate (#240)
    //
    // A session created by /fp/install or /adm/install alone (OAuth started, never finished) must
    // not be accepted as a logged-in session. SessionInterceptor/PartnerSessionInterceptor now
    // require a non-blank access_token, not just that a session record exists.

    private static String maxAgeOf(String setCookieHeader) {
        Matcher m = Pattern.compile("Max-Age=(\\d+)").matcher(setCookieHeader);
        assertThat(m.find()).as(setCookieHeader).isTrue();
        return m.group(1);
    }

    @Test
    void sessionGate_companySessionFromInstallAloneIsRejected() throws Exception {
        Rig rig = new Rig("online", null, null);
        MvcResult install = rig.mvc.perform(get("/fp/install").param("company_id", "1")).andReturn();
        assertThat(install.getResponse().getStatus()).isEqualTo(307);
        String[] cookie = install.getResponse().getHeader("Set-Cookie").split(";")[0].split("=", 2);

        MvcResult res = rig.mvc.perform(get("/api/token").param("company_id", "1")
                                               .cookie(new Cookie(cookie[0], cookie[1]))).andReturn();

        // the session exists (install saved it) but has no access_token: rejected the same way an
        // unknown session is in anApiRouteBehindTheSessionCookieGetsTheDecryptedToken above (wrapped
        // to 500 by ControllerInterceptor; see that test's comment for why it is 500 and not 401).
        assertThat(res.getResponse().getStatus()).isNotEqualTo(200);
    }

    @Test
    void sessionGate_companySessionAfterRealAuthIsAccepted() throws Exception {
        Rig rig = new Rig("online", null, null);

        Launch launch = launchCompany(rig, "1");
        MvcResult res = rig.mvc.perform(get("/api/token").param("company_id", "1")
                                               .cookie(new Cookie(launch.cookieName, launch.cookieValue))).andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        assertThat(res.getResponse().getContentAsString()).isEqualTo(FakeFyndServer.ONLINE_ACCESS);
    }

    @Test
    void sessionGate_partnerSessionFromInstallAloneIsRejected() throws Exception {
        Rig rig = new Rig("online", null, null);
        MvcResult install = rig.mvc.perform(get("/adm/install").param("organization_id", "7")).andReturn();
        assertThat(install.getResponse().getStatus()).isEqualTo(307);
        String[] cookie = install.getResponse().getHeader("Set-Cookie").split(";")[0].split("=", 2);

        MvcResult res = rig.mvc.perform(get("/papi/token").cookie(new Cookie(cookie[0], cookie[1]))).andReturn();

        assertThat(res.getResponse().getStatus()).isNotEqualTo(200);
    }

    @Test
    void sessionGate_partnerSessionAfterRealAuthIsAccepted() throws Exception {
        Rig rig = new Rig("online", null, null);

        Launch launch = launchPartner(rig, "7");
        MvcResult res = rig.mvc.perform(get("/papi/token").cookie(new Cookie(launch.cookieName, launch.cookieValue)))
                               .andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(200);
        assertThat(res.getResponse().getContentAsString()).isEqualTo(FakeFyndServer.ONLINE_ACCESS);
    }

    @Test
    void installSessions_nowExpireInFiveMinutesNotFifteen_company() throws Exception {
        Rig rig = new Rig("online", null, null);

        MvcResult install = rig.mvc.perform(get("/fp/install").param("company_id", "1")).andReturn();

        int maxAge = Integer.parseInt(maxAgeOf(install.getResponse().getHeader("Set-Cookie")));
        assertThat(maxAge).isLessThanOrEqualTo(300).isGreaterThan(290);
    }

    @Test
    void installSessions_nowExpireInFiveMinutesNotFifteen_partner() throws Exception {
        Rig rig = new Rig("online", null, null);

        MvcResult install = rig.mvc.perform(get("/adm/install").param("organization_id", "7")).andReturn();

        int maxAge = Integer.parseInt(maxAgeOf(install.getResponse().getHeader("Set-Cookie")));
        assertThat(maxAge).isLessThanOrEqualTo(300).isGreaterThan(290);
    }

    // ---------------------------------------------------------------- /fp/uninstall must be signed
    //
    // /fp/uninstall carries no session/cookie at all, so the x-fp-signature header the platform
    // already sends is the only thing that can prove a call is really from
    // the platform. uninstall_deletesTheEncryptedOfflineRow and
    // wrongKey_installFailsClosedAndDoesNotOverwriteTheRow_untilItIsDeleted above already cover the
    // regression case (a correctly signed call still works); these cover the rejections.

    @Test
    void uninstall_rejectsWithNoSignatureHeaderAtAll() throws Exception {
        Rig rig = new Rig("offline", null, null);
        launchCompany(rig, "1");
        String body = uninstallBody(rig.cluster, "1");

        MvcResult res = rig.mvc.perform(post("/fp/uninstall").contentType(MediaType.APPLICATION_JSON)
                                            .content(body)).andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void uninstall_rejectsAWrongSignature() throws Exception {
        Rig rig = new Rig("offline", null, null);
        launchCompany(rig, "1");
        String body = uninstallBody(rig.cluster, "1");

        MvcResult res = rig.mvc.perform(post("/fp/uninstall").contentType(MediaType.APPLICATION_JSON)
                                            .header("x-fp-signature", "not-the-real-signature")
                                            .content(body)).andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void uninstall_rejectsASignatureComputedForADifferentCompanyId() throws Exception {
        Rig rig = new Rig("offline", null, null);
        launchCompany(rig, "1");
        String signedForCompany1 = signUninstall(uninstallBody(rig.cluster, "1"));
        String tamperedBody = uninstallBody(rig.cluster, "2");

        MvcResult res = rig.mvc.perform(post("/fp/uninstall").contentType(MediaType.APPLICATION_JSON)
                                            .header("x-fp-signature", signedForCompany1)
                                            .content(tamperedBody)).andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void uninstall_rejectedCallNeverDeletesOrRunsTheCallback() throws Exception {
        Rig rig = new Rig("offline", null, null);
        launchCompany(rig, "1");
        assertThat(rig.storage.rows).containsKey(rig.offlineId("1"));

        MvcResult res = rig.mvc.perform(post("/fp/uninstall").contentType(MediaType.APPLICATION_JSON)
                                            .content(uninstallBody(rig.cluster, "1"))).andReturn(); // no signature

        assertThat(res.getResponse().getStatus()).isEqualTo(401);
        // proves the handler body (callback + session delete) never ran: the row is still there
        assertThat(rig.storage.rows).containsKey(rig.offlineId("1"));
    }

    @Test
    void uninstall_doesNotCrashOnABodyMissingClientIdOrCluster() throws Exception {
        Rig rig = new Rig("offline", null, null);
        launchCompany(rig, "1");

        MvcResult res = rig.mvc.perform(post("/fp/uninstall").contentType(MediaType.APPLICATION_JSON)
                                            .header("x-fp-signature", "anything")
                                            .content("{\"company_id\":\"1\"}")).andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void uninstall_doesNotCrashWithACompletelyEmptyBody() throws Exception {
        Rig rig = new Rig("offline", null, null);
        launchCompany(rig, "1");

        MvcResult res = rig.mvc.perform(post("/fp/uninstall").contentType(MediaType.APPLICATION_JSON)
                                            .content("{}")).andReturn();

        assertThat(res.getResponse().getStatus()).isEqualTo(401);
    }
}
