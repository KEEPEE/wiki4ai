package com.wiki4ai.delivery;

/**
 * WIKI4AI-225 (MR 1): whether a recipient could receive at all — asked
 * BEFORE an attempt, so "this agent has no session on that harness" is a
 * named answer rather than a delivery that silently goes nowhere.
 *
 * <p>The invariant: a negative answer always carries a reason naming the
 * recipient. A {@code deliverable=false} without a reason is exactly the
 * silent skip the card forbids, and the compact constructor refuses it.
 */
public record Deliverability(boolean deliverable, String recipient, String reason) {

    public Deliverability {
        if (recipient == null || recipient.isBlank()) {
            throw new IllegalArgumentException("a deliverability answer names its recipient");
        }
        if (!deliverable && (reason == null || reason.isBlank())) {
            throw new IllegalArgumentException(
                    "an undeliverable recipient must come back with a reason, never as a silent skip");
        }
    }

    public static Deliverability yes(String recipient) {
        return new Deliverability(true, recipient, null);
    }

    public static Deliverability no(String recipient, String reason) {
        return new Deliverability(false, recipient, reason);
    }
}
