package com.wiki4ai.external;

/**
 * WIKI4AI-231 (MR 1): what an adapter reports about one external issue at a
 * point in time — the read side of the future sync loop. Deliberately small:
 * no time fields in this MR (the DTO timezone guard's rule applies the moment
 * one would go on the wire); MR 2 adds fields additively if it needs them.
 */
public record ExternalIssueSnapshot(ExternalIssueRef ref, ExternalStatus status, String summary) {

    public ExternalIssueSnapshot {
        if (ref == null) {
            throw new IllegalArgumentException("a snapshot needs its reference");
        }
        if (status == null) {
            throw new IllegalArgumentException("a snapshot needs the external status, even an unknown one");
        }
    }
}
