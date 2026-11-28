package com.wiki4ai.service.wake;

import com.sun.net.httpserver.HttpServer;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.WakeDelivery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The generic webhook adapter of WIKI4AI-225, tested against a real HTTP server on an
 * ephemeral port. A mock would prove that the code calls something; the card's
 * acceptance is that <b>the signature is verifiable</b>, and only a receiver that
 * recomputes it over the bytes it actually got can prove that.
 */
@DisplayName("WIKI4AI-218: generic webhook adapter")
class WebhookDeliveryAdapterTest {

    private HttpServer server;
    private final List<String> bodies = new ArrayList<>();
    private final List<String> signatures = new ArrayList<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private int port;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            bodies.add(new String(body, StandardCharsets.UTF_8));
            signatures.add(exchange.getRequestHeaders().getFirst("X-Wiki4AI-Signature"));
            byte[] out = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private ActorWakeConfig config(String url, String secret) {
        ActorWakeConfig config = ActorWakeConfig.builder()
                .actorId(1L)
                .adapterType(WebhookDeliveryAdapter.TYPE)
                .urlTemplate(url)
                .windowMinutes(10)
                .enabled(true)
                .build();
        config.setSecret(secret);
        return config;
    }

    @Test
    @DisplayName("the receiver can verify the signature over the bytes it received")
    void signatureIsVerifiable() {
        String secret = "test-secret";
        DeliveryAdapter adapter = new WebhookDeliveryAdapter();
        DeliveryAdapter.DeliveryResult result = adapter.deliver(
                config("http://127.0.0.1:" + port + "/hook", secret),
                new DeliveryAdapter.WakeMessage("máš 3 novú udalosť vo wiki4ai — prečítaj inbox", 3, "comment"));

        assertEquals(WakeDelivery.OUTCOME_SENT, result.outcome(), result.detail());
        assertEquals(1, bodies.size());
        String header = signatures.get(0);
        assertNotNull(header, "a configured secret must produce a signature header");
        assertTrue(header.startsWith("sha256="), header);

        Mac mac;
        try {
            mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        } catch (java.security.GeneralSecurityException e) {
            throw new AssertionError(e);
        }
        byte[] expected = mac.doFinal(bodies.get(0).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : expected) {
            hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        assertEquals("sha256=" + hex, header,
                "the signature must be computed over the exact bytes that were sent");
        assertTrue(bodies.get(0).contains("prečítaj inbox"), bodies.get(0));
        assertTrue(bodies.get(0).contains("\"entries\":3"), bodies.get(0));
    }

    @Test
    @DisplayName("no secret means no signature header")
    void noSecretNoSignature() {
        DeliveryAdapter adapter = new WebhookDeliveryAdapter();
        adapter.deliver(config("http://127.0.0.1:" + port + "/hook", null),
                new DeliveryAdapter.WakeMessage("text", 1, "comment"));
        assertEquals(1, bodies.size());
        assertEquals(null, signatures.get(0));
    }

    @Test
    @DisplayName("a non-2xx answer is a failed delivery, not an exception")
    void serverErrorIsAFailure() {
        status.set(503);
        DeliveryAdapter adapter = new WebhookDeliveryAdapter();
        DeliveryAdapter.DeliveryResult result = adapter.deliver(
                config("http://127.0.0.1:" + port + "/hook", null),
                new DeliveryAdapter.WakeMessage("text", 1, "comment"));
        assertEquals(WakeDelivery.OUTCOME_FAILED, result.outcome());
        assertTrue(result.detail().contains("503"), result.detail());
    }

    @Test
    @DisplayName("file: and other schemes are refused before any request")
    void nonHttpSchemeIsRefused() {
        DeliveryAdapter adapter = new WebhookDeliveryAdapter();
        DeliveryAdapter.DeliveryResult result = adapter.deliver(
                config("file:///etc/passwd", null), new DeliveryAdapter.WakeMessage("text", 1, "comment"));
        assertEquals(WakeDelivery.OUTCOME_FAILED, result.outcome());
        assertTrue(result.detail().contains("http"), result.detail());
        assertTrue(bodies.isEmpty(), "nothing may be read or sent for a refused scheme");
    }

    @Test
    @DisplayName("an unreachable endpoint is a failure the caller can log")
    void unreachableIsAFailure() {
        DeliveryAdapter adapter = new WebhookDeliveryAdapter();
        DeliveryAdapter.DeliveryResult result = adapter.deliver(
                config("http://127.0.0.1:1/hook", null), new DeliveryAdapter.WakeMessage("text", 1, "comment"));
        assertEquals(WakeDelivery.OUTCOME_FAILED, result.outcome());
        assertTrue(result.detail().length() > 0);
    }

    // ── WI 104: the row may hold the secret only encrypted ─────────────────────

    private static WakeSecretCrypto cryptoWithTestKey() {
        byte[] raw = new byte[32];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (i * 3 + 2);
        }
        return new WakeSecretCrypto(Base64.getEncoder().encodeToString(raw));
    }

    @Test
    @DisplayName("WI 104: an encrypted row is signed with the decrypted secret")
    void encryptedRowIsSignedWithDecryptedSecret() {
        WakeSecretCrypto crypto = cryptoWithTestKey();
        String secret = "utajny-signing-secret";
        ActorWakeConfig config = config("http://127.0.0.1:" + port + "/hook", null);
        crypto.apply(config, secret);
        assertNull(config.getSecret(), "the row carries only the envelope");

        WebhookDeliveryAdapter adapter = new WebhookDeliveryAdapter();
        org.springframework.test.util.ReflectionTestUtils.setField(adapter, "secretCrypto", crypto);
        DeliveryAdapter.DeliveryResult result = adapter.deliver(config,
                new DeliveryAdapter.WakeMessage("text", 1, "comment"));

        assertEquals(WakeDelivery.OUTCOME_SENT, result.outcome(), result.detail());
        String header = signatures.get(0);
        assertNotNull(header, "an encrypted secret must still produce a signature header");
        // The receiver verifies against the PLAINTEXT secret — the encryption is at
        // rest only, the wire protocol is untouched.
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal(bodies.get(0).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : expected) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            assertEquals("sha256=" + hex, header);
        } catch (java.security.GeneralSecurityException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("WI 104: an encrypted row without the key fails named, and nothing is sent")
    void encryptedRowWithoutKeyFailsNamed() {
        WakeSecretCrypto crypto = cryptoWithTestKey();
        ActorWakeConfig config = config("http://127.0.0.1:" + port + "/hook", null);
        crypto.apply(config, "sealed-secret");

        // Hand-built adapter: no WakeSecretCrypto injected, exactly the state of an
        // instance that lost its WIKI4AI_WAKE_SECRET_KEY between restarts.
        DeliveryAdapter adapter = new WebhookDeliveryAdapter();
        DeliveryAdapter.DeliveryResult result = adapter.deliver(config,
                new DeliveryAdapter.WakeMessage("text", 1, "comment"));

        assertEquals(WakeDelivery.OUTCOME_FAILED, result.outcome(), result.detail());
        assertTrue(result.detail().contains("wiki4ai.wake.secret-key"), result.detail());
        assertTrue(bodies.isEmpty(), "nothing may be sent unsigned for a row that cannot be signed");
    }
}
