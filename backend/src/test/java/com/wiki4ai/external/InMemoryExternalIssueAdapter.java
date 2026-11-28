package com.wiki4ai.external;

import com.wiki4ai.exception.ExternalIssueNotFoundException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * WIKI4AI-231 (MR 1): the deterministic, in-memory implementation of the
 * adapter contract. It exists so the contract itself is testable before any
 * transport exists: every operation is pure string computation over a seeded
 * map. No network, no clock, no randomness — the tests that pin the card's
 * acceptance run against this class.
 *
 * <p>Lives in the test sources on purpose: production must not gain a class
 * that pretends to be a tracker. The real Jira/GitHub adapters arrive in
 * MR 2 and are held to the same tests through this same contract.
 */
final class InMemoryExternalIssueAdapter implements ExternalIssueAdapter {

    private final ExternalSource source;
    private final ExternalStatusMapping mapping;
    /** Keyed by the formatted externalRef string — the identity, again. */
    private final Map<String, ExternalIssueSnapshot> issues;
    /** WIKI4AI-231 MR3: carried comments, keyed by the same identity. */
    private final Map<String, List<String>> comments = new LinkedHashMap<>();

    InMemoryExternalIssueAdapter(ExternalSource source, ExternalStatusMapping mapping,
                                 Map<String, ExternalIssueSnapshot> seed) {
        this.source = source;
        this.mapping = mapping;
        this.issues = new LinkedHashMap<>(seed);
    }

    @Override
    public ExternalSource source() {
        return source;
    }

    @Override
    public ExternalIssueRef parseRef(String externalRef) {
        return ExternalRefSyntax.parse(source, externalRef);
    }

    @Override
    public String formatRef(ExternalIssueRef ref) {
        return ExternalRefSyntax.format(ref);
    }

    @Override
    public ExternalIssueSnapshot find(ExternalIssueRef ref) {
        String key = formatRef(ref);
        ExternalIssueSnapshot snapshot = issues.get(key);
        if (snapshot == null) {
            throw new ExternalIssueNotFoundException(key, source.key());
        }
        return snapshot;
    }

    @Override
    public ExternalStatus parseStatus(String rawExternalStatus) {
        if (rawExternalStatus == null || rawExternalStatus.isBlank()) {
            throw new IllegalArgumentException("the tracker status string must not be blank");
        }
        String wiki = mapping.wikiFor(rawExternalStatus);
        return wiki == null ? ExternalStatus.unknown(rawExternalStatus)
                : ExternalStatus.recognized(rawExternalStatus, wiki);
    }

    @Override
    public StatusComparison compareStatus(String wikiStatus, ExternalStatus externalStatus) {
        if (wikiStatus == null || wikiStatus.isBlank()) {
            throw new IllegalArgumentException("comparison needs the wiki side status");
        }
        if (externalStatus == null) {
            throw new IllegalArgumentException("comparison needs the external side status, "
                    + "an unknown one included");
        }
        // The external side being unknown outranks every other outcome: it is
        // the failure that loses the most information if it is not surfaced,
        // and the mapped expectation is still reported alongside it.
        String mapped = mapping.externalFor(wikiStatus);
        if (!externalStatus.recognized()) {
            return new StatusComparison(StatusMatch.UNKNOWN_EXTERNAL_STATUS,
                    wikiStatus, externalStatus.raw(), mapped);
        }
        if (mapped == null) {
            return new StatusComparison(StatusMatch.UNMAPPED_WIKI_STATUS,
                    wikiStatus, externalStatus.raw(), null);
        }
        StatusMatch match = mapped.equalsIgnoreCase(externalStatus.raw())
                ? StatusMatch.IN_SYNC : StatusMatch.DRIFT;
        return new StatusComparison(match, wikiStatus, externalStatus.raw(), mapped);
    }

    // ── WIKI4AI-231 MR3: the write side, still pure map computation ─────────

    @Override
    public void transitionTo(ExternalIssueRef ref, String targetExternalStatus) {
        String key = formatRef(ref);
        ExternalIssueSnapshot current = find(ref);
        String wiki = mapping.wikiFor(targetExternalStatus);
        if (wiki == null) {
            throw new com.wiki4ai.exception.ExternalAdapterException(
                    "no transition of '" + key + "' leads to status '"
                            + targetExternalStatus + "' — the mapping cannot reach it");
        }
        issues.put(key, new ExternalIssueSnapshot(current.ref(),
                ExternalStatus.recognized(targetExternalStatus, wiki), current.summary()));
    }

    @Override
    public void addComment(ExternalIssueRef ref, String text) {
        comments.computeIfAbsent(formatRef(ref), k -> new java.util.ArrayList<>()).add(text);
    }

    @Override
    public boolean hasCommentWithMarker(ExternalIssueRef ref, String marker) {
        return comments.getOrDefault(formatRef(ref), List.of()).stream()
                .anyMatch(comment -> comment.contains(marker));
    }

    // ── WIKI4AI-237 gap A: the create side, still pure map computation ───────

    /** Per-project counters, so a created key is deterministic and never reused. */
    private final Map<String, Integer> minted = new LinkedHashMap<>();

    /** What the last create stored, so a test can assert the draft reached the map. */
    private ExternalIssueSnapshot lastCreated;

    ExternalIssueSnapshot lastCreated() {
        return lastCreated;
    }

    @Override
    public ExternalIssueRef create(ExternalIssueDraft draft) {
        if (draft.source() != source) {
            throw new com.wiki4ai.exception.ExternalAdapterException(
                    "this adapter speaks " + source.key() + ", not " + draft.source().key());
        }
        // The separator is the grammar's own: Jira keys with '-', GitHub with '#'.
        String separator = source == ExternalSource.JIRA ? "-" : "#";
        int next = minted.merge(draft.projectRef(), 1, Integer::sum);
        String key = draft.projectRef() + separator + next;
        ExternalIssueRef ref = ExternalRefSyntax.parse(source, key);
        String wiki = mapping.wikiFor("Open");
        ExternalIssueSnapshot snapshot = new ExternalIssueSnapshot(ref,
                wiki == null ? ExternalStatus.unknown("Open")
                        : ExternalStatus.recognized("Open", wiki),
                draft.summary());
        issues.put(key, snapshot);
        lastCreated = snapshot;
        return ref;
    }
}
