package com.wiki4ai.delivery;

import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.repository.WakeDeliveryRepository;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

/**
 * WIKI4AI-225 MR2: the durable half of the delivery contract — the ledger of
 * attempts is {@code wake_deliveries} (V33) itself, never a second log.
 *
 * <h2>Why idempotency lives in the table</h2>
 * A process-local map would make "two calls, one effect" true only inside one
 * run. The card's property is stronger: two processes, two runs after a
 * restart — one effect. The unique index on {@code idempotency_key} (V46) is
 * the arbiter; a racing second writer loses the insert and reads back the
 * winner's row instead of delivering again.
 *
 * <h2>Unknown harness words and the CHECK</h2>
 * {@code wake_deliveries.outcome} is a CHECK over five words (V33). A harness
 * answering with a word outside that set cannot be written verbatim without
 * breaking the constraint — and coercing it silently would erase the fact the
 * operator asked about. So the row stores {@code failed} (an unknown answer is
 * not a success) and the detail keeps the harness's own word verbatim; the
 * returned {@link DeliveryStatus} keeps it too, raw and {@code recognized=false}.
 */
@Component
public class DeliveryLedger {

    /** Outcomes that consumed the coalescing window: something was attempted. */
    private static final List<String> ATTEMPT_OUTCOMES = List.of(
            WakeDelivery.OUTCOME_SENT, WakeDelivery.OUTCOME_FAILED, WakeDelivery.OUTCOME_BUSY);

    private static final int MAX_DETAIL = 500;

    private final WakeDeliveryRepository deliveries;

    public DeliveryLedger(WakeDeliveryRepository deliveries) {
        this.deliveries = deliveries;
    }

    /** SHA-256 hex of the message — the coalescing identity, never the text itself. */
    public static String fingerprint(String message) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] raw = digest.digest(message.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(raw.length * 2);
            for (byte b : raw) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the platform; any JVM without it is broken anyway.
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    /**
     * The outcome already recorded under this key, if any. {@code duplicate=true}:
     * the caller must not attempt delivery again.
     */
    public Optional<DeliveryOutcome> findByKey(String idempotencyKey) {
        return deliveries.findByIdempotencyKey(idempotencyKey).map(DeliveryLedger::toOutcome);
    }

    /** Was THIS message attempted for this actor inside the config's window? */
    public boolean attemptInsideWindow(long actorId, String messageSha256, int windowMinutes) {
        List<WakeDelivery> newest =
                deliveries.findTop1ByActorIdAndMessageSha256AndOutcomeInOrderByCreatedAtDesc(
                        actorId, messageSha256, ATTEMPT_OUTCOMES);
        if (newest.isEmpty()) {
            return false;
        }
        LocalDateTime at = newest.get(0).getCreatedAt();
        return at != null && at.isAfter(LocalDateTime.now().minusMinutes(windowMinutes));
    }

    /**
     * Append one decision to the log and return its outcome. A unique-key race on
     * the idempotency key is not an error: the loser reads the winner's row and
     * reports {@code duplicate=true} — one effect, one row, whichever process won.
     */
    public DeliveryOutcome log(DeliveryRequest request, String rawOutcome, String detail) {
        DeliveryStatus status = DeliveryStatus.of(rawOutcome);
        String column = status.recognized() ? status.raw() : WakeDelivery.OUTCOME_FAILED;
        String operatorDetail = status.recognized()
                ? detail
                : "harness answered '" + status.raw() + "' (unknown outcome)"
                        + (detail == null || detail.isBlank() ? "" : "; " + detail);
        try {
            WakeDelivery row = deliveries.save(WakeDelivery.builder()
                    .actorId(request.actorId())
                    .adapterType(request.channel())
                    .outcome(column)
                    .entryCount(request.entryCount())
                    .streams(request.streams())
                    .detail(clamp(operatorDetail))
                    .idempotencyKey(request.idempotencyKey())
                    .messageSha256(fingerprint(request.message()))
                    .build());
            return new DeliveryOutcome(status, clamp(operatorDetail),
                    row.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant(),
                    false, row.getId());
        } catch (DataIntegrityViolationException raced) {
            return findByKey(request.idempotencyKey()).orElseThrow(() ->
                    new IllegalStateException(
                            "the idempotency key was taken but its row cannot be read back", raced));
        }
    }

    private static DeliveryOutcome toOutcome(WakeDelivery row) {
        return new DeliveryOutcome(DeliveryStatus.of(row.getOutcome()), row.getDetail(),
                row.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant(),
                true, row.getId());
    }

    private static String clamp(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= MAX_DETAIL ? value : value.substring(0, MAX_DETAIL);
    }
}
