package com.wiki4ai.external;

/**
 * WIKI4AI-231 MR2: the one definition of {@link ExternalIssueAdapter#compareStatus}
 * semantics, shared by the fake and the real adapters so "drift" cannot mean
 * two things. MR 1's rules: unknown external status outranks everything,
 * unmapped wiki state is its own outcome, disagreement is DRIFT — never a
 * silent pass. Pure computation, inside the no-network model slice.
 */
public final class StatusComparisons {

    private StatusComparisons() {
    }

    public static ExternalIssueAdapter.StatusComparison compare(
            ExternalStatusMapping mapping, String wikiStatus, ExternalStatus externalStatus) {
        if (wikiStatus == null || wikiStatus.isBlank()) {
            throw new IllegalArgumentException("comparison needs the wiki side status");
        }
        if (externalStatus == null) {
            throw new IllegalArgumentException("comparison needs the external side status, "
                    + "an unknown one included");
        }
        String mapped = mapping.externalFor(wikiStatus);
        if (!externalStatus.recognized()) {
            return new ExternalIssueAdapter.StatusComparison(
                    ExternalIssueAdapter.StatusMatch.UNKNOWN_EXTERNAL_STATUS,
                    wikiStatus, externalStatus.raw(), mapped);
        }
        if (mapped == null) {
            return new ExternalIssueAdapter.StatusComparison(
                    ExternalIssueAdapter.StatusMatch.UNMAPPED_WIKI_STATUS,
                    wikiStatus, externalStatus.raw(), null);
        }
        ExternalIssueAdapter.StatusMatch match = mapped.equalsIgnoreCase(externalStatus.raw())
                ? ExternalIssueAdapter.StatusMatch.IN_SYNC : ExternalIssueAdapter.StatusMatch.DRIFT;
        return new ExternalIssueAdapter.StatusComparison(match, wikiStatus,
                externalStatus.raw(), mapped);
    }
}
