package com.wiki4ai.service.wake;

import com.wiki4ai.model.ActorWakeConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WI 104: the envelope of the wake-secret encryption, without a database.
 *
 * <p>The properties that matter here are the ones a database cannot show: the same
 * plaintext encrypts to different bytes each time (so the column is not an equality
 * oracle), a tampered envelope or a wrong key fails closed (GCM tag), and a missing
 * or malformed key makes the component report itself unavailable instead of
 * pretending.</p>
 */
@DisplayName("WI 104: wake secret envelope (AES-256-GCM)")
class WakeSecretCryptoTest {

    private static String keyB64(byte seed) {
        byte[] raw = new byte[WakeSecretCrypto.KEY_BYTES];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (seed + i);
        }
        return Base64.getEncoder().encodeToString(raw);
    }

    private static ActorWakeConfig configWithPlaintext(String secret) {
        ActorWakeConfig config = ActorWakeConfig.builder()
                .actorId(1L).adapterType("webhook").urlTemplate("http://x/hook")
                .windowMinutes(10).enabled(true).build();
        config.setSecret(secret);
        return config;
    }

    @Test
    @DisplayName("round-trip returns the exact plaintext, including non-ASCII")
    void roundTrip() {
        WakeSecretCrypto crypto = new WakeSecretCrypto(keyB64((byte) 7));
        assertTrue(crypto.available());
        String plain = "heslo-€\u010Dž-lú\u010De-fé 1234567890";
        assertEquals(plain, crypto.decrypt(crypto.encrypt(plain)));
    }

    @Test
    @DisplayName("the ciphertext is not the plaintext and is not deterministic")
    void freshIvPerEncryption() {
        WakeSecretCrypto crypto = new WakeSecretCrypto(keyB64((byte) 3));
        String plain = "glpat-DEMO-abcdef";
        String a = crypto.encrypt(plain);
        String b = crypto.encrypt(plain);
        assertFalse(a.contains(plain), a);
        assertNotEquals(a, b, "two encryptions of the same secret must not match");
        assertEquals(plain, crypto.decrypt(a));
        assertEquals(plain, crypto.decrypt(b));
    }

    @Test
    @DisplayName("a wrong key or a tampered envelope fails closed, never returns garbage")
    void failsClosed() {
        WakeSecretCrypto crypto = new WakeSecretCrypto(keyB64((byte) 11));
        String sealed = crypto.encrypt("secret-value");

        WakeSecretCrypto other = new WakeSecretCrypto(keyB64((byte) 12));
        assertThrows(IllegalStateException.class, () -> other.decrypt(sealed));

        // flip one base64 payload character into a different valid character
        char last = sealed.charAt(sealed.length() - 1);
        char flipped = last == 'A' ? 'B' : 'A';
        String tampered = sealed.substring(0, sealed.length() - 1) + flipped;
        assertThrows(IllegalStateException.class, () -> crypto.decrypt(tampered));

        assertThrows(IllegalStateException.class, () -> crypto.decrypt("not base64 !!"));
        assertThrows(IllegalStateException.class, () -> crypto.decrypt("aW52YWxpZA=="));
    }

    @Test
    @DisplayName("missing or malformed key: unavailable, and encrypt refuses rather than silently skipping")
    void noKeyIsUnavailable() {
        WakeSecretCrypto missing = new WakeSecretCrypto("");
        assertFalse(missing.available());
        assertThrows(IllegalStateException.class, () -> missing.encrypt("x"));

        assertFalse(new WakeSecretCrypto(null).available());
        // valid base64 but 16 bytes, not 32
        assertFalse(new WakeSecretCrypto(Base64.getEncoder().encodeToString(new byte[16])).available());
        // not base64 at all
        assertFalse(new WakeSecretCrypto("to nie je base64!").available());
    }

    @Nested
    @DisplayName("which column holds the row's secret")
    class ColumnResolution {

        @Test
        @DisplayName("apply() seals into the ciphertext column and clears the plaintext one")
        void applyMovesTheSecret() {
            WakeSecretCrypto crypto = new WakeSecretCrypto(keyB64((byte) 5));
            ActorWakeConfig config = configWithPlaintext("povodny-plain");
            crypto.apply(config, "novy-secret");
            assertNull(config.getSecret(), "the plaintext column must not keep a value");
            assertFalse(config.getSecretCiphertext().contains("novy-secret"));
            assertEquals("novy-secret", crypto.plainSecret(config));
        }

        @Test
        @DisplayName("plainSecret falls back to the legacy plaintext column when there is no envelope")
        void legacyRowStillReads() {
            WakeSecretCrypto crypto = new WakeSecretCrypto(keyB64((byte) 5));
            ActorWakeConfig legacy = configWithPlaintext("legacy-plain");
            assertEquals("legacy-plain", crypto.plainSecret(legacy));
        }

        @Test
        @DisplayName("an encrypted row cannot be read without a key — the error names the property")
        void encryptedRowNeedsKey() {
            WakeSecretCrypto crypto = new WakeSecretCrypto(keyB64((byte) 5));
            ActorWakeConfig config = configWithPlaintext(null);
            crypto.apply(config, "utajeny");

            WakeSecretCrypto keyless = new WakeSecretCrypto("");
            IllegalStateException e = assertThrows(IllegalStateException.class,
                    () -> keyless.plainSecret(config));
            assertTrue(e.getMessage().contains("wiki4ai.wake.secret-key"), e.getMessage());
        }
    }
}
