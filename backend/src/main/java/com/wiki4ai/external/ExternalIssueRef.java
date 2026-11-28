package com.wiki4ai.external;

/**
 * WIKI4AI-231 (MR 1): a parsed external issue reference — the neutral,
 * in-memory view of one {@code externalRef} string. The string on the work
 * item stays the authority (globally unique column, V20); this record is what
 * an adapter parses it into. {@code webUrl} is the human-facing link back to
 * the tracker — optional, never identity. Parsing and formatting are the
 * adapter's business (per-tracker grammar), so they live on
 * {@link ExternalIssueAdapter}; the round-trip contract
 * {@code formatRef(parseRef(s)).equals(s)} is asserted against every adapter.
 */
public record ExternalIssueRef(ExternalSource source, String externalId, String webUrl) {

    /** The {@code external_ref} column is VARCHAR(128); never outgrow it. */
    public static final int MAX_EXTERNAL_REF_LENGTH = 128;

    public ExternalIssueRef {
        if (source == null) {
            throw new IllegalArgumentException("external issue reference needs a source");
        }
        if (externalId == null || externalId.isBlank()) {
            throw new IllegalArgumentException("external issue reference needs a non-blank externalId");
        }
    }

    public static ExternalIssueRef of(ExternalSource source, String externalId) {
        return new ExternalIssueRef(source, externalId, null);
    }
}
