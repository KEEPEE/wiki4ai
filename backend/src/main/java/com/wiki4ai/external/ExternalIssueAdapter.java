package com.wiki4ai.external;

import com.wiki4ai.exception.ExternalIssueNotFoundException;
import com.wiki4ai.exception.UnmappableExternalRefException;

/**
 * WIKI4AI-231 (MR 1): the seam between wiki4ai work items and an external
 * tracker (Jira, GitHub Issues, …). The card's acceptance — "zmena trackera =
 * zmena adaptéra" — is exactly this interface: the sync engine only ever
 * talks to an {@code ExternalIssueAdapter}, and swapping trackers means
 * swapping the one class that knows a tracker's syntax and status vocabulary.
 *
 * <h2>What this MR deliberately is not</h2>
 * No implementation here reaches a network: no HTTP client, no base URL, no
 * credential. The only implementation is the deterministic in-memory adapter
 * in the test sources — the card's first split: contract and tests first,
 * reviewable before any secret or transport enters the change request.
 *
 * <h2>Failure contract</h2>
 * An unaddressable ref is an explicit {@link UnmappableExternalRefException};
 * a ref that parses but names no tracker issue is an
 * {@link ExternalIssueNotFoundException}. Neither may degrade into an empty
 * Optional or a skipped item. An unknown external <em>status</em> is the one
 * non-exception case — it stays a readable {@link ExternalStatus#unknown}
 * so a sync run can report it.
 */
public interface ExternalIssueAdapter {

    /** Which tracker this adapter speaks; matches the syntax it parses. */
    ExternalSource source();

    /**
     * Parse one {@code externalRef} string into its neutral form.
     *
     * @throws UnmappableExternalRefException when the string is not well-formed
     *         for this tracker. Explicit on purpose.
     */
    ExternalIssueRef parseRef(String externalRef);

    /**
     * Render a parsed reference back to its {@code externalRef} string.
     * Round-trip contract: {@code formatRef(parseRef(s)).equals(s)}.
     */
    String formatRef(ExternalIssueRef ref);

    /**
     * Read the external issue behind a parsed reference.
     *
     * @throws ExternalIssueNotFoundException when the reference is well-formed
     *         but the tracker has no such issue.
     */
    ExternalIssueSnapshot find(ExternalIssueRef ref);

    /**
     * Interpret one tracker status string through this project's mapping.
     * Never throws for an unrecognized value — the result is
     * {@link ExternalStatus#unknown(String)}, raw included.
     */
    ExternalStatus parseStatus(String rawExternalStatus);

    /**
     * Compare wiki side and external side and name the relationship
     * explicitly. A miss in either direction is an outcome, not an exception
     * and not a silent pass.
     */
    StatusComparison compareStatus(String wikiStatus, ExternalStatus externalStatus);

    /**
     * WIKI4AI-231 MR3: move the external issue to the status the project's
     * mapping prescribes. The adapter resolves the tracker's own mechanism —
     * Jira lists its transitions and picks the one leading to the named
     * status, GitHub writes the issue state — so no transition id and no
     * status word is ever hardcoded here.
     *
     * @throws com.wiki4ai.exception.ExternalAdapterException when the tracker
     *         cannot reach that status; the message names the target. Never a
     *         silent no-op.
     */
    void transitionTo(ExternalIssueRef ref, String targetExternalStatus);

    /**
     * WIKI4AI-231 MR3: post one comment on the external issue — the carrier
     * for the wiki's {@code result} comment. One call is exactly one comment;
     * not duplicating it across sync runs is the engine's job, via
     * {@link #hasCommentWithMarker}.
     */
    void addComment(ExternalIssueRef ref, String text);

    /**
     * WIKI4AI-237 gap A: create one issue in the tracker and return the
     * reference the wiki can bind. MR3 wrote to an issue the item already
     * pointed at; this is the door that produces that issue, which is what the
     * stack form's „vytvoriť Jira úlohu cez adaptér" needs.
     *
     * <p>The return is a parsed {@link ExternalIssueRef}, not a string: the
     * adapter has to show that what the tracker handed back is a reference this
     * wiki can address and store, and {@code formatRef} of it is what goes into
     * {@code external_ref}. A tracker that answers with something outside its
     * own grammar is an {@link com.wiki4ai.exception.ExternalAdapterException}
     * naming the raw value — never a binding that cannot be read back.
     *
     * <p>Abstract on purpose. A default that refused would let an adapter exist
     * without ever saying whether it can create; each implementation here says so.
     *
     * @throws com.wiki4ai.exception.ExternalAdapterException when the tracker
     *         refused the create, is unreachable, or answered with something
     *         this adapter cannot name. The message carries no credential.
     */
    ExternalIssueRef create(ExternalIssueDraft draft);

    /**
     * WIKI4AI-231 MR3: whether any comment on the external issue contains
     * {@code marker}. This is the read that turns a repeated sync run into a
     * no-op instead of a duplicate comment.
     */
    boolean hasCommentWithMarker(ExternalIssueRef ref, String marker);

    /** How wiki state and external status relate right now. */
    enum StatusMatch {
        /** The external status is what the mapping prescribes for the wiki state. */
        IN_SYNC,
        /** Both sides are understood but disagree — the sync engine's work item. */
        DRIFT,
        /** The project's mapping has no entry for this wiki state. */
        UNMAPPED_WIKI_STATUS,
        /** The tracker reports a status the mapping does not know; raw is preserved. */
        UNKNOWN_EXTERNAL_STATUS
    }

    /**
     * Result of {@link #compareStatus}. {@code externalRaw} is always the
     * tracker's own string, so even the two "we do not know" outcomes stay
     * reportable.
     */
    record StatusComparison(StatusMatch match, String wikiStatus, String externalRaw,
                            String mappedExternalStatus) {
        public StatusComparison {
            if (match == null || wikiStatus == null || externalRaw == null) {
                throw new IllegalArgumentException(
                        "a comparison needs its match, wiki status and the tracker's raw status");
            }
        }
    }
}
