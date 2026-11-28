package com.wiki4ai.service.wake;

import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.WakeDelivery;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * The generic HTTP webhook adapter (WIKI4AI-225: "generický HTTP webhook (HMAC podpis)").
 *
 * <h2>What it is for</h2>
 * Any harness or script that can expose an HTTP endpoint can be a wake target without
 * wiki4ai knowing anything about it. The signature is what lets the receiver prove the
 * call came from wiki4ai and not from whoever can guess the URL.
 *
 * <h2>Signature</h2>
 * {@code X-Wiki4AI-Signature: sha256=<hex HMAC of the exact request body>} using the
 * configured secret. It is computed over the bytes that are sent, not over a
 * re-serialisation of them, because a receiver can only verify what it received.
 *
 * <h2>Failures are returned, not thrown</h2>
 * A webhook that is down is a normal Tuesday. The caller logs {@code failed} and the
 * next tick tries again; an exception here would take the scheduler's loop down with it.
 */
@Slf4j
@Component
public class WebhookDeliveryAdapter implements DeliveryAdapter {

    public static final String TYPE = "webhook";

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_DETAIL = 500;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .build();

    /**
     * WI 104: resolves the plaintext secret from the encrypted column when the row
     * carries one. Optional on purpose: hand-built instances in tests have no key
     * to resolve with, and those configs hold plaintext — exactly what the
     * fallback in {@link #resolveSecret} assumes.
     */
    @Autowired(required = false)
    private WakeSecretCrypto secretCrypto;

    @Override
    public String type() {
        return TYPE;
    }

    /**
     * The secret to sign with, from whichever column holds it. A row encrypted at
     * rest cannot be delivered while the key is absent, and saying so is the whole
     * point: signing with a wrong key would produce a delivery that fails at the
     * receiver with a confusing 401 instead of failing here with the row's own
     * error.
     */
    private String resolveSecret(ActorWakeConfig config) {
        if (config.getSecretCiphertext() == null || config.getSecretCiphertext().isBlank()) {
            return config.getSecret();
        }
        if (secretCrypto == null || !secretCrypto.available()) {
            throw new IllegalStateException("wake secret is encrypted at rest but "
                    + "wiki4ai.wake.secret-key is not configured — cannot sign");
        }
        return secretCrypto.plainSecret(config);
    }

    @Override
    public DeliveryResult deliver(ActorWakeConfig config, WakeMessage message) {
        String url = config.getUrlTemplate() == null ? "" : config.getUrlTemplate().trim();
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED, "url_template is not a valid URI");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            // A wake config is written by a human and read by a scheduler. Refusing
            // file: or gopher: here is not paranoia about the writer, it is refusing
            // to turn a typo into a local file read.
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED,
                    "url_template must be http(s), got '" + scheme + "'");
        }

        String body = "{\"text\":" + quote(message.text())
                + ",\"entries\":" + message.entryCount()
                + ",\"streams\":" + quote(message.streams() == null ? "" : message.streams())
                + "}";

        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));

        String secret;
        try {
            secret = resolveSecret(config);
        } catch (IllegalStateException e) {
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED, clamp(e.getMessage()));
        }
        if (secret != null && !secret.isBlank()) {
            builder.header("X-Wiki4AI-Signature", "sha256=" + hmac(secret, body));
        }

        try {
            HttpResponse<String> response =
                    client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return new DeliveryResult(WakeDelivery.OUTCOME_SENT, "HTTP " + status);
            }
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED,
                    clamp("HTTP " + status + " " + trim(response.body())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED, "interrupted");
        } catch (Exception e) {
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED, clamp(e.getClass().getSimpleName()
                    + ": " + trim(e.getMessage())));
        }
    }

    private static String hmac(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(raw.length * 2);
            for (byte b : raw) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.GeneralSecurityException e) {
            // Unreachable for HmacSHA256; if it ever happened, an unsigned delivery is
            // better than no delivery, and the detail says why the header is missing.
            log.warn("HMAC unavailable, delivering unsigned: {}", e.getMessage());
            return "unavailable";
        }
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "") + "\"";
    }

    private static String trim(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("\\s+", " ").trim();
    }

    private static String clamp(String value) {
        return value.length() <= MAX_DETAIL ? value : value.substring(0, MAX_DETAIL);
    }
}
