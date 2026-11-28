package com.wiki4ai.service.wake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.WakeDelivery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The DSH adapter (WIKI4AI-218), tested against a local HTTP server that plays the
 * part of a DSH host. The body is asserted against the DSH protocol's own shape —
 * {@code sessionId} plus {@code contentBlocks[]} — because an adapter that sends
 * something else wakes nothing and still reports success.
 */
@DisplayName("WIKI4AI-218: DSH adapter")
class DshDeliveryAdapterTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private final List<String> bodies = new ArrayList<>();
    private final List<String> paths = new ArrayList<>();
    private final List<String> authHeaders = new ArrayList<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private String responseBody = "queued";
    private int port;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            paths.add(exchange.getRequestURI().getPath());
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] out = responseBody.getBytes(StandardCharsets.UTF_8);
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

    private ActorWakeConfig config(String url, String params, String secret) {
        ActorWakeConfig config = ActorWakeConfig.builder()
                .actorId(1L)
                .adapterType(DshDeliveryAdapter.TYPE)
                .urlTemplate(url)
                .windowMinutes(10)
                .enabled(true)
                .build();
        config.setParams(params);
        config.setSecret(secret);
        return config;
    }

    private DeliveryAdapter adapter() {
        return new DshDeliveryAdapter(mapper);
    }

    @Test
    @DisplayName("the prompt body is the DSH protocol's own shape")
    void bodyMatchesProtocol() throws Exception {
        DeliveryAdapter.DeliveryResult result = adapter().deliver(
                config("http://127.0.0.1:" + port + "/api/session.prompt",
                        "{\"sessionId\":\"sess-77\"}", null),
                new DeliveryAdapter.WakeMessage("máš 2 nové udalosti — prečítaj inbox", 2, "comment,mention"));

        assertEquals(WakeDelivery.OUTCOME_SENT, result.outcome(), result.detail());
        JsonNode body = mapper.readTree(bodies.get(0));
        assertEquals("sess-77", body.get("sessionId").asText());
        assertTrue(body.get("contentBlocks").isArray(), body.toString());
        assertEquals("text", body.get("contentBlocks").get(0).get("type").asText());
        assertTrue(body.get("contentBlocks").get(0).get("text").asText().contains("prečítaj inbox"));
    }

    @Test
    @DisplayName("{sessionId} in the URL is substituted")
    void placeholderIsSubstituted() {
        adapter().deliver(config("http://127.0.0.1:" + port + "/api/session/{sessionId}/prompt",
                "{\"sessionId\":\"abc\"}", null), new DeliveryAdapter.WakeMessage("t", 1, "comment"));
        assertEquals("/api/session/abc/prompt", paths.get(0));
    }

    @Test
    @DisplayName("the secret is sent as a bearer token")
    void secretBecomesBearerToken() {
        adapter().deliver(config("http://127.0.0.1:" + port + "/api/session.prompt",
                "{\"sessionId\":\"abc\"}", "w4a-token"), new DeliveryAdapter.WakeMessage("t", 1, "comment"));
        assertEquals("Bearer w4a-token", authHeaders.get(0));
    }

    @Test
    @DisplayName("a session mid-turn is busy, not a failure")
    void midTurnSessionIsBusy() {
        status.set(409);
        responseBody = "session is already running";
        DeliveryAdapter.DeliveryResult result = adapter().deliver(
                config("http://127.0.0.1:" + port + "/api/session.prompt",
                        "{\"sessionId\":\"abc\"}", null), new DeliveryAdapter.WakeMessage("t", 1, "comment"));
        assertEquals(WakeDelivery.OUTCOME_BUSY, result.outcome(), result.detail());
    }

    @Test
    @DisplayName("401 says what to do, because a wake without a token is a silent no-op")
    void unauthorizedExplainsTheToken() {
        status.set(401);
        responseBody = "authentication required";
        DeliveryAdapter.DeliveryResult result = adapter().deliver(
                config("http://127.0.0.1:" + port + "/api/session.prompt",
                        "{\"sessionId\":\"abc\"}", null), new DeliveryAdapter.WakeMessage("t", 1, "comment"));
        assertEquals(WakeDelivery.OUTCOME_FAILED, result.outcome());
        assertTrue(result.detail().contains("token"), result.detail());
    }

    @Test
    @DisplayName("no sessionId is a configuration error, and nothing is sent")
    void missingSessionIdSendsNothing() {
        DeliveryAdapter.DeliveryResult withoutParams = adapter().deliver(
                config("http://127.0.0.1:" + port + "/api/session.prompt", null, null),
                new DeliveryAdapter.WakeMessage("t", 1, "comment"));
        DeliveryAdapter.DeliveryResult wrongParams = adapter().deliver(
                config("http://127.0.0.1:" + port + "/api/session.prompt", "{\"foo\":1}", null),
                new DeliveryAdapter.WakeMessage("t", 1, "comment"));

        assertEquals(WakeDelivery.OUTCOME_FAILED, withoutParams.outcome());
        assertTrue(withoutParams.detail().contains("sessionId"), withoutParams.detail());
        assertEquals(WakeDelivery.OUTCOME_FAILED, wrongParams.outcome());
        assertTrue(bodies.isEmpty(), "a misconfigured wake must not knock on a DSH host");
    }

    @Test
    @DisplayName("a non-http scheme is refused before any request")
    void schemeIsRefused() {
        DeliveryAdapter.DeliveryResult result = adapter().deliver(
                config("file:///etc/passwd", "{\"sessionId\":\"abc\"}", null),
                new DeliveryAdapter.WakeMessage("t", 1, "comment"));
        assertEquals(WakeDelivery.OUTCOME_FAILED, result.outcome());
        assertTrue(result.detail().contains("http"), result.detail());
        assertNotNull(result.detail());
        assertTrue(bodies.isEmpty());
    }

    // ── WI 104: the row may hold the token only encrypted ──────────────────────

    private static WakeSecretCrypto cryptoWithTestKey() {
        byte[] raw = new byte[32];
        for (int i = 0; i < raw.length; i++) {
            raw[i] = (byte) (i * 5 + 4);
        }
        return new WakeSecretCrypto(java.util.Base64.getEncoder().encodeToString(raw));
    }

    @Test
    @DisplayName("WI 104: an encrypted row is delivered with the decrypted bearer token")
    void encryptedRowBearerIsDecrypted() {
        WakeSecretCrypto crypto = cryptoWithTestKey();
        ActorWakeConfig config = config("http://127.0.0.1:" + port + "/api/session.prompt",
                "{\"sessionId\":\"abc\"}", null);
        crypto.apply(config, "w4a-sealed-token");

        DshDeliveryAdapter adapter = new DshDeliveryAdapter(mapper);
        org.springframework.test.util.ReflectionTestUtils.setField(adapter, "secretCrypto", crypto);
        DeliveryAdapter.DeliveryResult result = adapter.deliver(config,
                new DeliveryAdapter.WakeMessage("t", 1, "comment"));

        assertEquals(WakeDelivery.OUTCOME_SENT, result.outcome(), result.detail());
        assertEquals("Bearer w4a-sealed-token", authHeaders.get(0),
                "the wire carries the plaintext token; the encryption is at rest only");
    }

    @Test
    @DisplayName("WI 104: an encrypted row without the key fails named, and nothing is sent")
    void encryptedRowWithoutKeyFailsNamed() {
        WakeSecretCrypto crypto = cryptoWithTestKey();
        ActorWakeConfig config = config("http://127.0.0.1:" + port + "/api/session.prompt",
                "{\"sessionId\":\"abc\"}", null);
        crypto.apply(config, "sealed-token");

        DeliveryAdapter.DeliveryResult result = adapter().deliver(config,
                new DeliveryAdapter.WakeMessage("t", 1, "comment"));

        assertEquals(WakeDelivery.OUTCOME_FAILED, result.outcome(), result.detail());
        assertTrue(result.detail().contains("wiki4ai.wake.secret-key"), result.detail());
        assertTrue(bodies.isEmpty(), "an un-authenticatable wake must not knock on a DSH host");
    }
}
