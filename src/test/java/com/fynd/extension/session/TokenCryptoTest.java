package com.fynd.extension.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fynd.extension.error.FdkTokenCryptoError;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class TokenCryptoTest {

    private static final String SID = "session-1";
    private static final SecureRandom RANDOM = new SecureRandom();

    // produced by the published JavaScript library (fdk-extension-javascript) with key bytes 0..31
    private static final String JS_KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
    private static final String JS_VALUE =
            "enc:v1:default:kIA7lW1Ht8UOrIEp:cDJLa3mPkjVqzdunSm9hcg==:V/BJM5pCze5sDJLwp6t90bZEVbCvcPMHDzL9";

    static String newKey() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    /** A key that contains "+" and "/", so its URL-safe form is really a different string. */
    static String keyWithSymbols() {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) 0xfb);
        return Base64.getEncoder().encodeToString(bytes);
    }

    // changes the first character of one ':' separated part (3 = iv, 4 = tag, 5 = ciphertext)
    static String tamper(String value, int part) {
        String[] parts = value.split(":");
        parts[part] = (parts[part].charAt(0) == 'A' ? "B" : "A") + parts[part].substring(1);
        return String.join(":", parts);
    }

    static String withPart(String value, int index, byte[] bytes) {
        String[] parts = value.split(":", -1);
        parts[index] = Base64.getEncoder().encodeToString(bytes);
        return String.join(":", parts);
    }

    static byte[] bytesOf(String value, int index) {
        return Base64.getDecoder().decode(value.split(":")[index]);
    }

    private TokenCrypto tc;

    @BeforeEach
    void setUp() {
        tc = new TokenCrypto(newKey());
    }

    @Nested
    class Key {

        @Test
        void acceptsABase64KeyOf32Bytes() {
            new TokenCrypto(newKey());
        }

        @Test
        void rejectsKeysOfTheWrongSizeOrEmpty() {
            for (int size : new int[] {0, 1, 16, 24, 31, 33, 64}) {
                byte[] bytes = new byte[size];
                RANDOM.nextBytes(bytes);
                String key = Base64.getEncoder().encodeToString(bytes);
                assertThatThrownBy(() -> new TokenCrypto(key)).isInstanceOf(IllegalArgumentException.class)
                                                              .hasMessageContaining("token_encryption_key");
            }
            assertThatThrownBy(() -> new TokenCrypto(null)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new TokenCrypto("")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new TokenCrypto("   ")).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void rejectsAKeyStringThatIsDamagedEvenIfTheRestStillDecodesTo32Bytes() {
            String good = newKey(); // 44 characters, ends with one "="
            Map<String, String> damaged = Map.ofEntries(
                    Map.entry("wrapped in quotes", "\"" + good + "\""),
                    Map.entry("wrapped in single quotes", "'" + good + "'"),
                    Map.entry("a stray symbol inside", good.substring(0, 10) + "!" + good.substring(10)),
                    Map.entry("a stray space inside", good.substring(0, 10) + " " + good.substring(10)),
                    Map.entry("a newline inside", good.substring(0, 10) + "\n" + good.substring(10)),
                    Map.entry("a trailing symbol", good + "!"),
                    Map.entry("a variable name in front", "TOKEN_ENCRYPTION_KEY=" + good),
                    Map.entry("no = padding", good.replaceAll("=+$", "")),
                    Map.entry("extra = padding", good + "="),
                    Map.entry("url-safe characters",
                              keyWithSymbols().replace('+', '-').replace('/', '_')),
                    Map.entry("hex instead of base64", hex(32)));
            damaged.forEach((name, key) -> assertThatThrownBy(() -> new TokenCrypto(key))
                    .as(name).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("token_encryption_key"));
        }

        @Test
        void acceptsSpacesOrANewlineAroundTheKey() {
            String good = newKey();
            String value = new TokenCrypto(good).encryptValue("my-token", SID);
            for (String padded : new String[] {"  " + good, good + "\n", "\t" + good + "  \r\n"}) {
                assertThat(new TokenCrypto(padded).decryptValue(value, SID)).isEqualTo("my-token");
            }
        }

        private String hex(int bytes) {
            byte[] b = new byte[bytes];
            RANDOM.nextBytes(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : b) {
                sb.append(String.format("%02x", x));
            }
            return sb.toString();
        }
    }

    @Nested
    class Values {

        @Test
        void usesTheDocumentedFormat() {
            String value = tc.encryptValue("my-token", SID);
            String[] parts = value.split(":");
            assertThat(parts).hasSize(6);
            assertThat(Arrays.copyOfRange(parts, 0, 3)).containsExactly("enc", "v1", "default");
            assertThat(bytesOf(value, 3)).hasSize(12); // iv
            assertThat(bytesOf(value, 4)).hasSize(16); // auth tag
            assertThat(value).doesNotContain("my-token");
        }

        @Test
        void givesBackWhatWasEncrypted() {
            List<String> values = List.of("a", "short-token", "a:b:c with : colons", "tökén-✓-日本語",
                                          "x".repeat(3000),
                                          "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signature-part_-");
            for (String v : values) {
                assertThat(tc.decryptValue(tc.encryptValue(v, SID), SID)).isEqualTo(v);
            }
        }

        @Test
        void usesANewIvEveryTime() {
            String a = tc.encryptValue("same-token", SID);
            String b = tc.encryptValue("same-token", SID);
            assertThat(a).isNotEqualTo(b);
            assertThat(tc.decryptValue(a, SID)).isEqualTo("same-token");
            assertThat(tc.decryptValue(b, SID)).isEqualTo("same-token");
        }

        @Test
        void bindsTheValueToTheSessionId() {
            String value = tc.encryptValue("my-token", "session-a");
            assertThatThrownBy(() -> tc.decryptValue(value, "session-b")).isInstanceOf(FdkTokenCryptoError.class)
                                                                         .hasMessageContaining("Failed to decrypt");
            assertThat(tc.decryptValue(value, "session-a")).isEqualTo("my-token");
        }

        @Test
        void cannotBeReadWithAnotherKey() {
            String value = tc.encryptValue("my-token", SID);
            assertThatThrownBy(() -> new TokenCrypto(newKey()).decryptValue(value, SID))
                    .isInstanceOf(FdkTokenCryptoError.class).hasMessageContaining("Failed to decrypt");
        }

        @Test
        void detectsAChangeToTheIvTheTagOrTheCiphertext() {
            String value = tc.encryptValue("my-token", SID);
            for (int part : new int[] {3, 4, 5}) {
                assertThatThrownBy(() -> tc.decryptValue(tamper(value, part), SID))
                        .as("part " + part).isInstanceOf(FdkTokenCryptoError.class)
                        .hasMessageContaining("Failed to decrypt");
            }
        }

        @Test
        void failsWithAClearErrorOnABrokenValue() {
            for (String broken : new String[] {"enc:v1:default:onlyone", "enc:v1:default:::", "enc:v1:default:not-base64!!:also-bad:????",
                                               "enc:v1:default", "enc:v1:"}) {
                assertThatThrownBy(() -> tc.decryptValue(broken, SID)).as(broken)
                                                                      .isInstanceOf(FdkTokenCryptoError.class)
                                                                      .hasMessageContaining("Failed to decrypt");
            }
        }

        @Test
        void rejectsAKeyIdItDoesNotKnow() {
            String value = tc.encryptValue("my-token", SID).replace(":default:", ":rotated:");
            assertThatThrownBy(() -> tc.decryptValue(value, SID)).isInstanceOf(FdkTokenCryptoError.class)
                                                                 .hasMessageContaining("unknown key id \"rotated\"");
        }

        @Test
        void leavesEmptyValuesAlone() {
            assertThat(tc.encryptValue(null, SID)).isNull();
            assertThat(tc.encryptValue("", SID)).isEmpty();
        }

        @Test
        void doesNotEncryptTwice() {
            String value = tc.encryptValue("my-token", SID);
            assertThat(tc.encryptValue(value, SID)).isEqualTo(value);
        }

        @Test
        void returnsValuesThatWereNeverEncryptedAsTheyAre() {
            assertThat(tc.decryptValue("plain-token", SID)).isEqualTo("plain-token");
            assertThat(tc.decryptValue(null, SID)).isNull();
        }

        @Test
        void addsASmallPredictableSize() {
            String token = "x".repeat(1000);
            assertThat(tc.encryptValue(token, SID).length()).isLessThan((int) Math.ceil(token.length() * 4 / 3.0) + 80);
        }
    }

    @Nested
    class TagAndIvLength {

        @Test
        void alwaysWritesA16ByteTagAndA12ByteIv() {
            for (int i = 0; i < 20; i++) {
                String value = tc.encryptValue("token-" + i + "-" + "x".repeat(i), SID);
                assertThat(bytesOf(value, 3)).hasSize(12);
                assertThat(bytesOf(value, 4)).hasSize(16);
            }
        }

        @Test
        void refusesATagThatWasCutShortEvenThoughItIsAPrefixOfTheRealOne() {
            String value = tc.encryptValue("my-token", SID);
            byte[] tag = bytesOf(value, 4);
            for (int length : new int[] {15, 12, 8, 4, 2, 1, 0}) {
                String cut = withPart(value, 4, Arrays.copyOf(tag, length));
                assertThatThrownBy(() -> tc.decryptValue(cut, SID)).as(length + " byte tag")
                                                                   .isInstanceOf(FdkTokenCryptoError.class)
                                                                   .hasMessageContaining("Failed to decrypt");
            }
        }

        @Test
        void refusesATagLongerThan16Bytes() {
            String value = tc.encryptValue("my-token", SID);
            byte[] longer = Arrays.copyOf(bytesOf(value, 4), 20);
            assertThatThrownBy(() -> tc.decryptValue(withPart(value, 4, longer), SID))
                    .isInstanceOf(FdkTokenCryptoError.class).hasMessageContaining("Failed to decrypt");
        }

        @Test
        void refusesAnIvThatIsNot12Bytes() {
            String value = tc.encryptValue("my-token", SID);
            for (int length : new int[] {0, 8, 11, 13, 16}) {
                byte[] iv = new byte[length];
                RANDOM.nextBytes(iv);
                assertThatThrownBy(() -> tc.decryptValue(withPart(value, 3, iv), SID)).as(length + " byte iv")
                                                                                    .isInstanceOf(FdkTokenCryptoError.class)
                                                                                    .hasMessageContaining("Failed to decrypt");
            }
        }

        @Test
        void stillDecryptsANormalValue() {
            assertThat(tc.decryptValue(tc.encryptValue("my-token", SID), SID)).isEqualTo("my-token");
        }
    }

    @Nested
    class WholeSession {

        private Session offline() {
            Session s = new Session("sid-offline", true);
            s.setCompanyId("1");
            s.setState("state-1");
            s.setScope(List.of("company/products"));
            s.setExpires("2030-01-01T00:00:00+00:00");
            s.setAccessMode("offline");
            s.setAccessToken("ACCESS");
            s.setRefreshToken("REFRESH");
            s.setCurrentUser(Map.of("id", "u1"));
            s.setExpiresIn(3599L);
            s.setExtensionId("EXT");
            s.setAccessTokenValidity(1900000000000L);
            return s;
        }

        @Test
        void encryptsTheTwoTokenFieldsAndNothingElse() {
            Session row = offline();
            Session out = tc.protect(row);
            assertThat(out.getAccessToken()).startsWith("enc:v1:");
            assertThat(out.getRefreshToken()).startsWith("enc:v1:");
            assertThat(out.getId()).isEqualTo("sid-offline");
            assertThat(out.getCompanyId()).isEqualTo("1");
            assertThat(out.getState()).isEqualTo("state-1");
            assertThat(out.getScope()).containsExactly("company/products");
            assertThat(out.getExpires()).isEqualTo("2030-01-01T00:00:00+00:00");
            assertThat(out.getAccessMode()).isEqualTo("offline");
            assertThat(out.getCurrentUser()).containsEntry("id", "u1");
            assertThat(out.getExpiresIn()).isEqualTo(3599L);
            assertThat(out.getExtensionId()).isEqualTo("EXT");
            assertThat(out.getAccessTokenValidity()).isEqualTo(1900000000000L);
        }

        @Test
        void doesNotChangeTheSessionItIsGiven() {
            Session row = offline();
            tc.protect(row);
            assertThat(row.getAccessToken()).isEqualTo("ACCESS");
            assertThat(row.getRefreshToken()).isEqualTo("REFRESH");
        }

        @Test
        void roundTripsAnOfflineAndAnOnlineSession() {
            Session off = offline();
            Session revealed = tc.reveal(tc.protect(off), "sid-offline");
            assertThat(revealed.getAccessToken()).isEqualTo("ACCESS");
            assertThat(revealed.getRefreshToken()).isEqualTo("REFRESH");

            Session on = new Session("sid-online", true);
            on.setAccessMode("online");
            on.setAccessToken("ONLINE");
            Session onRevealed = tc.reveal(tc.protect(on), "sid-online");
            assertThat(onRevealed.getAccessToken()).isEqualTo("ONLINE");
            assertThat(onRevealed.getRefreshToken()).isNull();
        }

        @Test
        void keepsAMissingRefreshTokenMissing() {
            Session on = new Session("sid-online", true);
            on.setAccessToken("ONLINE");
            assertThat(tc.protect(on).getRefreshToken()).isNull();
        }

        @Test
        void canBeAppliedTwiceWithoutDoubleEncryption() {
            Session once = tc.protect(offline());
            Session twice = tc.protect(once);
            assertThat(twice.getAccessToken()).isEqualTo(once.getAccessToken());
            assertThat(twice.getRefreshToken()).isEqualTo(once.getRefreshToken());
        }

        @Test
        void revealsASessionWhereOnlyOneFieldWasEncrypted() {
            Session mixed = offline();
            mixed.setRefreshToken(tc.encryptValue("REFRESH", "sid-offline"));
            Session out = tc.reveal(mixed, "sid-offline");
            assertThat(out.getAccessToken()).isEqualTo("ACCESS");
            assertThat(out.getRefreshToken()).isEqualTo("REFRESH");
        }

        @Test
        void failsTheWholeSessionWhenOneFieldCannotBeDecrypted() {
            Session protectedRow = tc.protect(offline());
            protectedRow.setRefreshToken(tamper(protectedRow.getRefreshToken(), 5));
            assertThatThrownBy(() -> tc.reveal(protectedRow, "sid-offline")).isInstanceOf(FdkTokenCryptoError.class)
                                                                            .hasMessageContaining("Failed to decrypt");
        }

        @Test
        void assertNotEncryptedThrowsOnlyForEncryptedTokens() {
            Session enc = tc.protect(offline());
            assertThatThrownBy(() -> TokenCrypto.assertNotEncrypted(enc)).isInstanceOf(FdkTokenCryptoError.class)
                                                                         .hasMessageContaining("token_encryption_key");
            TokenCrypto.assertNotEncrypted(offline());
            TokenCrypto.assertNotEncrypted(new Session("x", true));
        }

        @Test
        void aSessionToStringDoesNotShowTheTokens() {
            assertThat(offline().toString()).doesNotContain("ACCESS").doesNotContain("REFRESH");
        }
    }

    @Nested
    class InteroperabilityWithTheJavaScriptLibrary {

        @Test
        void decryptsAValueProducedByTheJavaScriptLibrary() {
            TokenCrypto js = new TokenCrypto(JS_KEY);
            assertThat(js.decryptValue(JS_VALUE, "session-interop")).isEqualTo("oa-interop-token-0123456789");
        }

        @Test
        void aJavaScriptValueIsBoundToItsSessionIdHere_too() {
            TokenCrypto js = new TokenCrypto(JS_KEY);
            assertThatThrownBy(() -> js.decryptValue(JS_VALUE, "another-session")).isInstanceOf(FdkTokenCryptoError.class);
        }

        // lets a script check the other direction: -Dinterop.out=<file> writes a value made here for the JS library to read
        @Test
        void writesAValueForTheJavaScriptLibraryToRead() throws Exception {
            String out = System.getProperty("interop.out");
            if (out == null) {
                return;
            }
            String value = new TokenCrypto(JS_KEY).encryptValue("oa-java-made-token-9876543210", "session-interop");
            Files.writeString(Path.of(out), JS_KEY + "\n" + "session-interop" + "\n" + value + "\n", StandardCharsets.UTF_8);
        }
    }
}
