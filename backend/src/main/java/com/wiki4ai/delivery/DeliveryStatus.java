package com.wiki4ai.delivery;

/**
 * WIKI4AI-225 (MR 1): the outcome of one delivery attempt, as the harness
 * itself words it.
 *
 * <h2>One vocabulary, the one the log already has</h2>
 * {@code wake_deliveries.outcome} (migration V33) is a CHECK over
 * {@code sent, coalesced, busy, failed, skipped}. This enum mirrors it exactly —
 * the card forbids a second delivery identity, and a second word list for the
 * same fact would be one. {@link #of(String)} is the only bridge between the
 * stored string and this type.
 *
 * <h2>An unknown status never disappears</h2>
 * A harness that answers with a word outside the vocabulary (a future adapter
 * reporting {@code queued}, say) yields {@code recognized=false} with
 * {@code kind=UNKNOWN} and the raw string kept verbatim. Deleting or coercing
 * the raw value would make the operator's question "what did the harness
 * actually say?" unanswerable — the same invariant WIKI4AI-231 enforces for
 * external tracker statuses.
 */
public record DeliveryStatus(String raw, boolean recognized, Kind kind) {

    /** The closed outcome vocabulary of {@code wake_deliveries.outcome} (V33). */
    public enum Kind {
        SENT, COALESCED, BUSY, FAILED, SKIPPED, UNKNOWN
    }

    public DeliveryStatus {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("a delivery status needs the harness's raw value");
        }
        if (recognized && kind == Kind.UNKNOWN) {
            throw new IllegalArgumentException("a recognized status cannot be UNKNOWN");
        }
        if (!recognized && kind != Kind.UNKNOWN) {
            throw new IllegalArgumentException("an unrecognized status must stay UNKNOWN, raw kept");
        }
    }

    /** Parse one stored/reported outcome string. Never throws — unknown stays readable. */
    public static DeliveryStatus of(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("a delivery status needs the harness's raw value");
        }
        String trimmed = raw.trim();
        for (Kind kind : Kind.values()) {
            if (kind != Kind.UNKNOWN && kind.name().equalsIgnoreCase(trimmed)) {
                return new DeliveryStatus(trimmed, true, kind);
            }
        }
        return new DeliveryStatus(trimmed, false, Kind.UNKNOWN);
    }

    /** A status this code produced itself — raw is the vocabulary word. */
    public static DeliveryStatus of(Kind kind) {
        if (kind == Kind.UNKNOWN) {
            throw new IllegalArgumentException("an UNKNOWN status must carry the harness's raw word");
        }
        return new DeliveryStatus(kind.name().toLowerCase(), true, kind);
    }
}
