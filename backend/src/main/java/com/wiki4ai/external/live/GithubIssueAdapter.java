package com.wiki4ai.external.live;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.exception.ExternalAdapterException;
import com.wiki4ai.exception.ExternalIssueNotFoundException;
import com.wiki4ai.external.ExternalIssueAdapter;
import com.wiki4ai.external.ExternalIssueDraft;
import com.wiki4ai.external.ExternalIssueRef;
import com.wiki4ai.external.ExternalIssueSnapshot;
import com.wiki4ai.external.ExternalRefSyntax;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.ExternalStatus;
import com.wiki4ai.external.ExternalStatusMapping;
import com.wiki4ai.external.StatusComparisons;

import java.util.Map;

/**
 * WIKI4AI-231 MR2: the GitHub Issues REST adapter. "open"/"closed" read through
 * the project's mapping; unmapped stays unmapped. Same failure contract as Jira.
 */
public class GithubIssueAdapter implements ExternalIssueAdapter {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ExternalHttpTransport transport;
    private final String baseUrl;
    private final String authorizationHeader;
    private final ExternalStatusMapping mapping;

    public GithubIssueAdapter(ExternalHttpTransport transport, String baseUrl,
                              String authorizationHeader, ExternalStatusMapping mapping) {
        this.transport = transport;
        this.baseUrl = baseUrl;
        this.authorizationHeader = authorizationHeader;
        this.mapping = mapping;
    }

    @Override
    public ExternalSource source() {
        return ExternalSource.GITHUB;
    }

    @Override
    public ExternalIssueRef parseRef(String externalRef) {
        return ExternalRefSyntax.parse(ExternalSource.GITHUB, externalRef);
    }

    @Override
    public String formatRef(ExternalIssueRef ref) {
        return ExternalRefSyntax.format(ref);
    }

    @Override
    public ExternalIssueSnapshot find(ExternalIssueRef ref) {
        // "owner/repo#N" splits back into the REST path segments; the ref
        // string itself stays the identity (ExternalRefSyntax re-checks it).
        String formatted = formatRef(ref);
        String path = formatted.substring(0, formatted.indexOf('#'))
                + "/issues/" + formatted.substring(formatted.indexOf('#') + 1);
        String body = transport.get(baseUrl + "/repos/" + path,
                Map.of("Authorization", authorizationHeader,
                        "Accept", "application/vnd.github+json"));
        if (body == null) {
            throw new ExternalIssueNotFoundException(formatted, source().key());
        }
        JsonNode issue;
        try {
            issue = JSON.readTree(body);
        } catch (Exception e) {
            throw new ExternalAdapterException(
                    "the github response for '" + formatted + "' is not readable JSON");
        }
        String rawStatus = issue.path("state").asText("");
        if (rawStatus.isBlank()) {
            throw new ExternalAdapterException(
                    "the github response for '" + formatted + "' carries no state");
        }
        return new ExternalIssueSnapshot(ref, parseStatus(rawStatus),
                issue.path("title").asText(""));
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
        return StatusComparisons.compare(mapping, wikiStatus, externalStatus);
    }

    // ── WIKI4AI-231 MR3: the write side ──────────────────────────────────────

    @Override
    public void transitionTo(ExternalIssueRef ref, String targetExternalStatus) {
        // A GitHub issue's state vocabulary is open/closed — the mapping may
        // name either, nothing else. Naming the rejected target is the point:
        // a mapping to "Done" is a configuration error a human has to see.
        String state = switch (targetExternalStatus == null
                ? "" : targetExternalStatus.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "closed" -> "closed";
            case "open" -> "open";
            default -> throw new ExternalAdapterException("a github issue state is open or "
                    + "closed; the project mapping asks for '" + targetExternalStatus
                    + "' — map the wiki state to one of these two");
        };
        transport.put(issuePath(ref), postHeaders(), "{\"state\":\"" + state + "\"}");
    }

    @Override
    public void addComment(ExternalIssueRef ref, String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("a tracker comment needs text");
        }
        try {
            transport.post(commentsPath(ref), postHeaders(),
                    JSON.writeValueAsString(Map.of("body", text)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ExternalAdapterException(
                    "the github comment body for '" + formatRef(ref) + "' could not be written");
        }
    }

    // ── WIKI4AI-237 gap A: the create side ───────────────────────────────────

    /**
     * GitHub REST {@code POST /repos/{owner}/{repo}/issues}: title and body are
     * plain strings (no document format here, unlike Jira). The answer carries
     * the issue {@code number}, which is what turns {@code owner/repo} into the
     * reference wiki4ai binds — {@code owner/repo#N}, re-checked against this
     * adapter's grammar before it is returned.
     */
    @Override
    public ExternalIssueRef create(ExternalIssueDraft draft) {
        if (draft == null) {
            throw new IllegalArgumentException("creating a github issue needs a draft");
        }
        if (draft.source() != source()) {
            throw new IllegalArgumentException("a github adapter cannot create a "
                    + draft.source().key() + " issue");
        }
        String answer;
        try {
            java.util.Map<String, Object> fields = new java.util.LinkedHashMap<>();
            fields.put("title", draft.summary());
            if (draft.description() != null && !draft.description().isBlank()) {
                fields.put("body", draft.description());
            }
            answer = transport.post(baseUrl + "/repos/" + draft.projectRef() + "/issues",
                    postHeaders(), JSON.writeValueAsString(fields));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ExternalAdapterException(
                    "the github create body for '" + draft.projectRef() + "' could not be written");
        }
        if (answer == null) {
            throw new ExternalAdapterException("github has no repository '"
                    + draft.projectRef() + "' — the create was refused before any issue");
        }
        String number;
        try {
            number = JSON.readTree(answer).path("number").asText("");
        } catch (Exception e) {
            throw new ExternalAdapterException(
                    "the github create answer for '" + draft.projectRef()
                            + "' is not readable JSON");
        }
        if (number.isBlank()) {
            throw new ExternalAdapterException("the github create answer for '"
                    + draft.projectRef() + "' carries no issue number — nothing was bound");
        }
        String candidate = draft.projectRef() + "#" + number;
        try {
            ExternalIssueRef created = ExternalIssueRef.of(source(), candidate);
            formatRef(created); // the grammar re-check: what is returned must read back
            return created;
        } catch (com.wiki4ai.exception.UnmappableExternalRefException e) {
            throw new ExternalAdapterException("github created issue " + number + " in '"
                    + draft.projectRef() + "', which renders as '" + candidate
                    + "' — not a github reference this wiki can bind");
        }
    }

    @Override
    public boolean hasCommentWithMarker(ExternalIssueRef ref, String marker) {
        if (marker == null || marker.isBlank()) {
            throw new IllegalArgumentException("a comment marker must not be blank");
        }
        String body = transport.get(commentsPath(ref), headers());
        if (body == null) {
            throw new ExternalIssueNotFoundException(formatRef(ref), source().key());
        }
        try {
            return JSON.readTree(body).findValuesAsText("body").stream()
                    .anyMatch(comment -> comment.contains(marker));
        } catch (Exception e) {
            throw new ExternalAdapterException(
                    "the github comment list for '" + formatRef(ref) + "' is not readable JSON");
        }
    }

    /** {@code owner/repo#N} splits back into REST path segments; the ref string stays the identity. */
    private String issuePath(ExternalIssueRef ref) {
        String formatted = formatRef(ref);
        return baseUrl + "/repos/" + formatted.substring(0, formatted.indexOf('#'))
                + "/issues/" + formatted.substring(formatted.indexOf('#') + 1);
    }

    private String commentsPath(ExternalIssueRef ref) {
        return issuePath(ref) + "/comments";
    }

    private Map<String, String> headers() {
        return Map.of("Authorization", authorizationHeader,
                "Accept", "application/vnd.github+json");
    }

    private Map<String, String> postHeaders() {
        return Map.of("Authorization", authorizationHeader,
                "Accept", "application/vnd.github+json", "Content-Type", "application/json");
    }
}
