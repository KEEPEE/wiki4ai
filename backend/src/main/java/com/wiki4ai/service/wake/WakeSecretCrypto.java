package com.wiki4ai.service.wake;

import com.wiki4ai.model.ActorWakeConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Server-side encryption at rest for wake secrets (WI 104, follow-up WIKI4AI-218).
 *
 * <h2>Why not the vault's scheme</h2>
 * The vault (V29) is end-to-end: the server stores blobs it can never read, because
 * the key never reaches it. That works for the vault because the server never needs
 * the plaintext. A wake secret is the opposite case: the backend HMAC-signs the
 * webhook body and puts the DSH token in a Bearer header at delivery time, so a
 * scheme the server cannot decrypt would break the feature it protects. What is
 * achievable here is encryption at rest against the database: someone who reads a
 * table dump, a backup or a SQL log sees ciphertext, and the key lives in the
 * backend's environment, not in the table.
 *
 * <h2>The envelope</h2>
 * AES-256-GCM, random 12-byte IV per encryption, 128-bit auth tag, stored as
 * base64(iv || ciphertext || tag) in {@code secret_ciphertext}. GCM rather than
 * CBC because the auth tag is what turns a silently tampered row into a hard
 * failure: a flipped byte under CBC decrypts to garbage that would be sent as a
 * signature or token, and the delivery would fail somewhere else with a confusing
 * 401. Under GCM the row fails here, with the row's own error. Two encryptions of
 * the same plaintext differ (fresh IV), so the column is not an equality oracle.
 *
 * <h2>No key is a decision, not an accident</h2>
 * Without {@code wiki4ai.wake.secret-key} the component reports itself unavailable
 * and writes keep the status quo ante: plaintext in {@code secret}. That is
 * deliberately not a startup failure — an instance that cannot boot because a new
 * optional property is missing is an outage caused by the security card itself —
 * but it is logged at WARN on startup and at ERROR when the value is set yet
 * malformed, so the missing key is visible in the log rather than inferred from
 * a table dump. Rows already encrypted cannot be delivered while the key is
 * absent: the adapters fail the delivery with a message naming the property,
 * because signing with a wrong or missing key would be a silent correctness bug
 * dressed as a success.
 */
@Slf4j
@Component
public class WakeSecretCrypto {

    static final int IV_BYTES = 12;
    static final int TAG_BITS = 128;
    static final int KEY_BYTES = 32;

    private final byte[] key;
    private final SecureRandom random = new SecureRandom();

    public WakeSecretCrypto(@Value("${wiki4ai.wake.secret-key:}") String keyB64) {
        byte[] parsed = null;
        if (keyB64 != null && !keyB64.isBlank()) {
            try {
                byte[] candidate = Base64.getDecoder().decode(keyB64.trim());
                if (candidate.length == KEY_BYTES) {
                    parsed = candidate;
                }
            } catch (IllegalArgumentException ignored) {
                // reported below as the same malformed-key case
            }
            if (parsed == null) {
                log.error("wiki4ai.wake.secret-key is set but is not a base64-encoded {}-byte key; "
                        + "wake secrets keep being stored in plaintext (status quo ante). "
                        + "Generate one with: openssl rand -base64 32", KEY_BYTES);
            }
        } else {
            log.warn("wiki4ai.wake.secret-key is not set: wake secrets are stored in plaintext. "
                    + "Set WIKI4AI_WAKE_SECRET_KEY to a base64 256-bit key to encrypt them at rest.");
        }
        this.key = parsed;
    }

    /** True when a usable key is configured. */
    public boolean available() {
        return key != null;
    }

    /** base64(iv || ciphertext || tag) — never the plaintext, never deterministic. */
    public String encrypt(String plaintext) {
        if (key == null) {
            throw new IllegalStateException("wiki4ai.wake.secret-key is not configured");
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] envelope = new byte[iv.length + sealed.length];
            System.arraycopy(iv, 0, envelope, 0, iv.length);
            System.arraycopy(sealed, 0, envelope, iv.length, sealed.length);
            return Base64.getEncoder().encodeToString(envelope);
        } catch (GeneralSecurityException e) {
            // AES/GCM is mandated by the JLS; failing here means the JVM is broken.
            throw new IllegalStateException("wake secret encryption failed: " + e.getMessage(), e);
        }
    }

    /**
     * The plaintext behind an envelope. Fails loudly on a wrong key or a tampered
     * row — the GCM tag is checked before a single byte is handed to a caller that
     * would sign or authenticate with it.
     */
    public String decrypt(String envelopeB64) {
        if (key == null) {
            throw new IllegalStateException("wake secret is encrypted but wiki4ai.wake.secret-key "
                    + "is not configured — cannot decrypt");
        }
        try {
            byte[] envelope = Base64.getDecoder().decode(envelopeB64);
            if (envelope.length <= IV_BYTES) {
                throw new IllegalArgumentException("envelope too short");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(TAG_BITS, envelope, 0, IV_BYTES));
            byte[] plain = cipher.doFinal(envelope, IV_BYTES, envelope.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("wake secret could not be decrypted "
                    + "(wrong key or tampered row): " + e.getMessage(), e);
        }
    }

    /**
     * The plaintext secret of a config row, whichever column holds it: the
     * encrypted column when the row has one, the legacy plaintext column
     * otherwise. The fallback is not leniency about plaintext — it is the status
     * quo ante for rows written before this card, which the backfill moves.
     */
    public String plainSecret(ActorWakeConfig config) {
        if (config.getSecretCiphertext() != null && !config.getSecretCiphertext().isBlank()) {
            return decrypt(config.getSecretCiphertext());
        }
        return config.getSecret();
    }

    /** Route a new plaintext secret to the encrypted column and clear the plaintext one. */
    public void apply(ActorWakeConfig config, String plaintext) {
        config.setSecretCiphertext(encrypt(plaintext));
        config.setSecret(null);
    }
}
