package com.wiki4ai.service;

/**
 * A reviewer's verdict on one change (WIKI4AI-230, part 4b).
 * <p>
 * The vocabulary belongs to the comment kind {@code review} (WIKI4AI-230 !9:
 * {@code ok | ok-with-notes | blocker}). This enum is the shape the merge
 * calculator consumes, so the calculator does not parse JSON payloads.
 * <p>
 * <b>An unrecognised value is {@link #NONE}, never {@link #OK}.</b> Failing
 * closed is the whole point: a verdict the backend cannot read must not be what
 * lets a merge through. {@code NONE} also covers "nobody has reviewed yet",
 * which is the common case and is not an error.
 * <p>
 * Drift risk, stated rather than hidden: the strings below are a second copy of
 * the verdict vocabulary. When !9 lands in this branch's base, the mapping gets a
 * guard test that compares these literals against
 * {@code WorkItemComment.VERDICT_OK} and friends — the same failure mode as the
 * comment-kind list duplicated between Java and the MCP server, and the reason
 * the guard belongs in a test and not in a comment.
 */
public enum ReviewVerdict {

    OK,
    OK_WITH_NOTES,
    BLOCKER,
    NONE;

    /**
     * Map the {@code verdict} field of a {@code review} comment payload.
     * Case- and whitespace-tolerant; anything unrecognisable is {@link #NONE}.
     */
    public static ReviewVerdict fromCommentValue(String value) {
        if (value == null) {
            return NONE;
        }
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        switch (normalized) {
            case "ok":
                return OK;
            case "ok-with-notes":
                return OK_WITH_NOTES;
            case "blocker":
                return BLOCKER;
            default:
                return NONE;
        }
    }

    /** Did a reviewer clear this change, notes included? */
    public boolean isCleared() {
        return this == OK || this == OK_WITH_NOTES;
    }
}
