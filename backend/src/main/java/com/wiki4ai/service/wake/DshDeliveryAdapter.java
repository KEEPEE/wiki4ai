package com.wiki4ai.service.wake;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.WakeDelivery;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * The DSH adapter of WIKI4AI-218: it puts a sentence into a DSH session, which is what
 * wakes a DSH manager.
 *
 * <h2>What was verified, and what was not</h2>
 * The body shape is the installed DSH protocol's own
 * {@code SessionPromptParams}: {@code {sessionId, contentBlocks[]}} with one
 * {@code {type:"text", text}} block. The route on this instance answers 401, so it
 * exists and requires a token — which is why the configured secret is sent as a bearer
 * token and is never shown back.
 *
 * <p>What I did <b>not</b> verify is what DSH does with a prompt that arrives while
 * the session is already working. The card forbids interrupting a running turn, and
 * guessing here would be a bug with someone else's session in it. So the adapter does
 * not pretend: a rejection that looks like "busy" is reported as {@code busy}, and the
 * caller leaves the inbox cursor where it is, so the wake is retried after the window
 * instead of being lost. The constraint is satisfied by making the retry safe, not by
 * assuming the harness's behaviour.</p>
 *
 * <h2>Why the session id is a parameter and not a URL</h2>
 * The URL is where DSH lives; the session is which agent lives there. Keeping them
 * apart means an operator can change one without rewriting the other, and the
 * acceptance of WIKI4AI-225 — switching adapters is a config change — stays true when
 * two managers share one DSH host.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DshDeliveryAdapter implements DeliveryAdapter {

    public static final String TYPE = "dsh";
    /** Placeholder an operator can put in the URL when DSH routes per session. */
    public static final String SESSION_PLACEHOLDER = "{sessionId}";

    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_DETAIL = 500;

    private final ObjectMapper objectMapper;

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .build();

    /**
     * WI 104: resolves the plaintext token from the encrypted column when the row
     * carries one. Optional for the reason stated on the same field of
     * {@link WebhookDeliveryAdapter}: hand-built test instances hold plaintext.
     */
    @Autowired(required = false)
    private WakeSecretCrypto secretCrypto;

    private String resolveSecret(ActorWakeConfig config) {
        if (config.getSecretCiphertext() == null || config.getSecretCiphertext().isBlank()) {
            return config.getSecret();
        }
        if (secretCrypto == null || !secretCrypto.available()) {
            throw new IllegalStateException("wake secret is encrypted at rest but "
                    + "wiki4ai.wake.secret-key is not configured — cannot authenticate");
        }
        return secretCrypto.plainSecret(config);
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public DeliveryResult deliver(ActorWakeConfig config, WakeMessage message) {
        String sessionId = sessionIdOf(config);
        if (sessionId == null) {
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED,
                    "params must carry a sessionId, e.g. {\"sessionId\": \"a1b2c3\"}");
        }

        // The placeholder is substituted before the URL is parsed: braces are not legal
        // in a URI, so parsing first would reject a template that is perfectly correct.
        String url = (config.getUrlTemplate() == null ? "" : config.getUrlTemplate().trim())
                .replace(SESSION_PLACEHOLDER, sessionId);
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED, "url_template is not a valid URI");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED,
                    "url_template must be http(s), got '" + scheme + "'");
        }
        String body = "{\"sessionId\":" + quote(sessionId)
                + ",\"contentBlocks\":[{\"type\":\"text\",\"text\":" + quote(message.text()) + "}]}";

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
            builder.header("Authorization", "Bearer " + secret.trim());
        }

        try {
            HttpResponse<String> response =
                    client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return new DeliveryResult(WakeDelivery.OUTCOME_SENT, "HTTP " + status);
            }
            if (status == 401 || status == 403) {
                return new DeliveryResult(WakeDelivery.OUTCOME_FAILED, clamp(
                        "HTTP " + status + " — the DSH endpoint needs a token; put it in the"
                                + " wake secret (write-only). Body: " + trim(response.body())));
            }
            if (looksBusy(status, response.body())) {
                return new DeliveryResult(WakeDelivery.OUTCOME_BUSY, clamp(
                        "HTTP " + status + " " + trim(response.body())));
            }
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED,
                    clamp("HTTP " + status + " " + trim(response.body())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED, "interrupted");
        } catch (Exception e) {
            return new DeliveryResult(WakeDelivery.OUTCOME_FAILED,
                    clamp(e.getClass().getSimpleName() + ": " + trim(e.getMessage())));
        }
    }

    /**
     * A session that is mid-turn is the expected reason for a rejection, and the one
     * case where the wake must be retried rather than dropped or forced.
     */
    private boolean looksBusy(int status, String body) {
        if (status == 409 || status == 423 || status == 429) {
            return true;
        }
        String text = body == null ? "" : body.toLowerCase();
        return status >= 400 && status < 500
                && (text.contains("busy") || text.contains("running") || text.contains("queue"));
    }

    private String sessionIdOf(ActorWakeConfig config) {
        String params = config.getParams();
        if (params == null || params.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(params);
            JsonNode sessionId = node.get("sessionId");
            return sessionId == null || sessionId.asText().isBlank() ? null : sessionId.asText().trim();
        } catch (Exception e) {
            // Written through validateParams, so this only happens for a row written
            // before that check existed. Say what is wrong instead of failing cryptically.
            log.warn("wake params are not readable JSON: {}", e.getMessage());
            return null;
        }
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "") + "\"";
    }

    private static String trim(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }

    private static String clamp(String value) {
        return value.length() <= MAX_DETAIL ? value : value.substring(0, MAX_DETAIL);
    }
}
