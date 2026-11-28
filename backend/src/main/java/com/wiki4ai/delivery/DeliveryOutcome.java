package com.wiki4ai.delivery;

import java.time.Instant;

/**
 * WIKI4AI-225 (MR 1): what one delivery call produced.
 *
 * <h2>One row of the existing log, not a new one</h2>
 * {@code deliveryLogId} is the id of the {@code wake_deliveries} row (V33)
 * this attempt corresponds to — the log stays the single delivery identity.
 * It is null only while an attempt has not been logged yet; an adapter that
 * performed an effect must be able to name its row. An idempotent repeat
 * returns the SAME id with {@code duplicate=true}: one effect, one row,
 * however many calls hit the same key.
 *
 * <h2>{@code detail} is operator-facing</h2>
 * A short reason or error, never a credential — the same rule the wake log
 * already carries. Unknown harness statuses keep their raw word inside
 * {@code status}, so the detail never has to paraphrase them away.
 */
public record DeliveryOutcome(
        DeliveryStatus status,
        String detail,
        Instant attemptedAtUtc,
        boolean duplicate,
        Long deliveryLogId) {

    public DeliveryOutcome {
        if (status == null) {
            throw new IllegalArgumentException("a delivery outcome carries a status");
        }
        if (attemptedAtUtc == null) {
            throw new IllegalArgumentException("a delivery outcome carries its UTC instant");
        }
    }
}
