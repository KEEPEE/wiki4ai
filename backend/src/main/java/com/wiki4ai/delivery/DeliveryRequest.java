package com.wiki4ai.delivery;

import java.time.Instant;

/**
 * WIKI4AI-225 (MR 1): one request to deliver a message to an agent.
 *
 * <h2>It hangs off what already exists, it does not replace it</h2>
 * {@code wakeConfigId} is the row in {@code actor_wake_configs} (V33) that
 * decided this delivery — per-actor adapter choice and policy live there and
 * only there. {@code entryCount} and {@code streams} mirror the columns of
 * {@code wake_deliveries}, so one request and its logged row describe the same
 * fact in the same words. No second delivery identity is introduced.
 *
 * <h2>{@code idempotencyKey} is the dedup contract</h2>
 * Two requests carrying the same key are one delivery: an adapter must produce
 * one effect and the second call reports {@code duplicate=true}. The key is
 * opaque (the caller's business — an inbox cursor range, an event id); the
 * adapter only compares it.
 *
 * <h2>Times are UTC</h2>
 * {@code requestedAtUtc} is an {@link Instant}, never a naive local time —
 * the delivery log answers "when" across hosts and the WIKI4AI-221 rule that
 * time on the wire is zone-qualified.
 */
public record DeliveryRequest(
        String idempotencyKey,
        long actorId,
        Long wakeConfigId,
        String channel,
        String recipient,
        String message,
        int entryCount,
        String streams,
        Instant requestedAtUtc) {

    public DeliveryRequest {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("a delivery request needs its idempotency key");
        }
        if (wakeConfigId == null) {
            throw new IllegalArgumentException(
                    "a delivery request names the actor_wake_configs row that authorized it");
        }
        if (channel == null || channel.isBlank()) {
            throw new IllegalArgumentException("a delivery request names its channel (adapter type)");
        }
        if (recipient == null || recipient.isBlank()) {
            throw new IllegalArgumentException("a delivery request names its recipient");
        }
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("a delivery request carries a message");
        }
        if (entryCount < 0) {
            throw new IllegalArgumentException("entryCount counts inbox entries and cannot be negative");
        }
        if (requestedAtUtc == null) {
            throw new IllegalArgumentException("a delivery request carries its UTC instant");
        }
    }
}
