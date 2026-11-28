package com.wiki4ai.external;

/**
 * WIKI4AI-231 (MR 1): one status as read from an external tracker.
 *
 * <p>The invariant this record exists to enforce: an unrecognized external
 * status never disappears. {@code raw} is the tracker's own string and is kept
 * whatever else happens; {@code recognized} says whether the project's status
 * mapping could place it; {@code wikiStatus} is filled only when it could.
 * Silently treating "In Testing" as "not done" would lose information, which
 * the card's acceptance forbids.
 */
public record ExternalStatus(String raw, boolean recognized, String wikiStatus) {

    public ExternalStatus {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("external status needs the tracker's raw value");
        }
        if (recognized && (wikiStatus == null || wikiStatus.isBlank())) {
            throw new IllegalArgumentException("a recognized external status must name its wiki status");
        }
        if (!recognized && wikiStatus != null) {
            throw new IllegalArgumentException("an unrecognized external status must not invent a wiki status");
        }
    }

    /** The mapping placed this raw value onto a wiki work item state. */
    public static ExternalStatus recognized(String raw, String wikiStatus) {
        return new ExternalStatus(raw, true, wikiStatus);
    }

    /** The mapping has no entry for this raw value — kept readable as unknown. */
    public static ExternalStatus unknown(String raw) {
        return new ExternalStatus(raw, false, null);
    }
}
