package com.wiki4ai.external;

import com.wiki4ai.exception.UnmappableExternalRefException;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WIKI4AI-231 (MR 1): the reference grammars, in one place so the round-trip
 * contract of {@link ExternalIssueAdapter} has a single definition shared by
 * the in-memory adapter here and the real adapters later.
 *
 * <p>The {@code externalRef} string is the identity — parsing never rewrites
 * it and {@link #format} returns the same string, so a binding cannot drift
 * into a second identity (230/237 share this column and its global
 * uniqueness). A reference outside its source's grammar is rejected with
 * {@link UnmappableExternalRefException}, never quietly normalized. Grammars:
 * Jira {@code PROJECTKEY-N}, GitHub {@code owner/repo#N} — pure string
 * computation; whether the issue exists is what {@link ExternalIssueAdapter#find} answers.
 */
public final class ExternalRefSyntax {

    private static final Pattern JIRA = Pattern.compile("([A-Z][A-Z0-9]{1,9})-([1-9][0-9]*)");
    private static final Pattern GITHUB =
            Pattern.compile("([A-Za-z0-9][A-Za-z0-9._-]*)/([A-Za-z0-9][A-Za-z0-9._-]*)#([1-9][0-9]*)");

    private ExternalRefSyntax() {
    }

    /** Parse one ref string for the given source; explicit failure on a miss. */
    public static ExternalIssueRef parse(ExternalSource source, String externalRef) {
        if (source == null) {
            throw new IllegalArgumentException("parsing an external ref needs its source");
        }
        if (externalRef == null || externalRef.isBlank()) {
            throw new UnmappableExternalRefException(String.valueOf(externalRef), source.key(),
                    "the reference is blank");
        }
        if (externalRef.length() > ExternalIssueRef.MAX_EXTERNAL_REF_LENGTH) {
            throw new UnmappableExternalRefException(externalRef, source.key(),
                    "it is longer than " + ExternalIssueRef.MAX_EXTERNAL_REF_LENGTH
                            + " characters, the external_ref column width");
        }
        Pattern pattern = switch (source) {
            case JIRA -> JIRA;
            case GITHUB -> GITHUB;
        };
        Matcher matcher = pattern.matcher(externalRef);
        if (!matcher.matches()) {
            throw new UnmappableExternalRefException(externalRef, source.key(),
                    "it does not match the " + source.key() + " reference grammar");
        }
        return ExternalIssueRef.of(source, externalRef);
    }

    /** Render a parsed reference back to its string form, re-checked against
     *  the source grammar so the round-trip cannot be broken by a hand-built ref. */
    public static String format(ExternalIssueRef ref) {
        if (ref == null) {
            throw new IllegalArgumentException("cannot format a null external reference");
        }
        parse(ref.source(), ref.externalId());
        return ref.externalId();
    }

    /**
     * WIKI4AI-231 MR3: which source's grammar accepts this ref — the routing
     * question the sync loop asks when a work item carries only the ref
     * string. The two grammars are disjoint (GitHub needs '/' and '#', Jira
     * needs neither), so at most one matches. {@code null} means no adapter
     * can speak this ref; that is a routing miss the caller must report
     * explicitly, never route to a default tracker.
     */
    public static ExternalSource sourceOf(String externalRef) {
        if (externalRef == null || externalRef.isBlank()
                || externalRef.length() > ExternalIssueRef.MAX_EXTERNAL_REF_LENGTH) {
            return null;
        }
        if (JIRA.matcher(externalRef).matches()) {
            return ExternalSource.JIRA;
        }
        if (GITHUB.matcher(externalRef).matches()) {
            return ExternalSource.GITHUB;
        }
        return null;
    }
}
