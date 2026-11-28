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

import java.util.List;
import java.util.Map;

/**
 * WIKI4AI-231 MR2: the Jira Cloud REST adapter — Jira's URL shape and status
 * vocabulary only; ref grammar, comparison and the failure contract are MR 1's
 * model, reused unchanged. A 404 is the explicit
 * {@link ExternalIssueNotFoundException}, a malformed response an
 * {@link ExternalAdapterException}. No thrown message contains a header or token.
 */
public class JiraIssueAdapter implements ExternalIssueAdapter {

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * WIKI4AI-237 gap A: the issue type a create falls back to when the caller
     * named none. Jira requires one and will not invent it; "Task" is the type
     * every company-managed project has. A caller whose project renamed or
     * removed it gets the tracker's own refusal (503 with the status code), not
     * a silently different issue type.
     */
    public static final String DEFAULT_ISSUE_TYPE = "Task";

    private final ExternalHttpTransport transport;
    private final String baseUrl;
    private final String authorizationHeader;
    private final ExternalStatusMapping mapping;

    public JiraIssueAdapter(ExternalHttpTransport transport, String baseUrl,
                            String authorizationHeader, ExternalStatusMapping mapping) {
        this.transport = transport;
        this.baseUrl = baseUrl;
        this.authorizationHeader = authorizationHeader;
        this.mapping = mapping;
    }

    @Override
    public ExternalSource source() {
        return ExternalSource.JIRA;
    }

    @Override
    public ExternalIssueRef parseRef(String externalRef) {
        return ExternalRefSyntax.parse(ExternalSource.JIRA, externalRef);
    }

    @Override
    public String formatRef(ExternalIssueRef ref) {
        return ExternalRefSyntax.format(ref);
    }

    @Override
    public ExternalIssueSnapshot find(ExternalIssueRef ref) {
        String body = transport.get(baseUrl + "/rest/api/3/issue/" + ref.externalId(),
                Map.of("Authorization", authorizationHeader,
                        "Accept", "application/json"));
        if (body == null) {
            throw new ExternalIssueNotFoundException(formatRef(ref), source().key());
        }
        JsonNode fields;
        try {
            fields = JSON.readTree(body).path("fields");
        } catch (Exception e) {
            throw new ExternalAdapterException(
                    "the jira response for '" + ref.externalId() + "' is not readable JSON");
        }
        String rawStatus = fields.path("status").path("name").asText("");
        if (rawStatus.isBlank()) {
            throw new ExternalAdapterException(
                    "the jira response for '" + ref.externalId() + "' carries no status name");
        }
        return new ExternalIssueSnapshot(ref, parseStatus(rawStatus),
                fields.path("summary").asText(""));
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
        if (targetExternalStatus == null || targetExternalStatus.isBlank()) {
            throw new IllegalArgumentException("the target status must not be blank");
        }
        String listBody = transport.get(
                baseUrl + "/rest/api/3/issue/" + ref.externalId() + "/transitions", headers());
        if (listBody == null) {
            throw new ExternalIssueNotFoundException(formatRef(ref), source().key());
        }
        String transitionId = null;
        try {
            for (JsonNode transition : JSON.readTree(listBody).path("transitions")) {
                if (targetExternalStatus.equalsIgnoreCase(
                        transition.path("to").path("name").asText(""))) {
                    transitionId = transition.path("id").asText("");
                    break;
                }
            }
        } catch (Exception e) {
            throw new ExternalAdapterException(
                    "the jira transition list for '" + ref.externalId() + "' is not readable JSON");
        }
        if (transitionId == null || transitionId.isBlank()) {
            // Explicit, naming the target: a workflow that cannot reach the
            // mapped status is a configuration fact a human must see, not a skip.
            throw new ExternalAdapterException("no jira transition of '" + ref.externalId()
                    + "' leads to status '" + targetExternalStatus
                    + "' — the project mapping names a status this workflow cannot reach");
        }
        try {
            transport.post(baseUrl + "/rest/api/3/issue/" + ref.externalId() + "/transitions",
                    postHeaders(), JSON.writeValueAsString(
                            Map.of("transition", Map.of("id", transitionId))));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ExternalAdapterException(
                    "the jira transition body for '" + ref.externalId() + "' could not be written");
        }
    }

    @Override
    public void addComment(ExternalIssueRef ref, String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("a tracker comment needs text");
        }
        try {
            transport.post(baseUrl + "/rest/api/3/issue/" + ref.externalId() + "/comment",
                    postHeaders(), adfComment(text));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ExternalAdapterException(
                    "the jira comment body for '" + ref.externalId() + "' could not be written");
        }
    }

    // ── WIKI4AI-237 gap A: the create side ───────────────────────────────────

    /**
     * Jira Cloud REST v3 {@code POST /rest/api/3/issue}: the content of the
     * issue is one {@code fields} object — the project by its key, the summary
     * as a plain string, the description as an ADF document (the same shape the
     * comment write uses, because Jira takes ADF for both). The answer is
     * {@code {id, key, self}}; the {@code key} is the reference wiki4ai binds,
     * and it is re-checked against this adapter's own grammar before it is
     * returned. A key that does not parse is reported with the tracker's raw
     * value, never bound.
     */
    @Override
    public ExternalIssueRef create(ExternalIssueDraft draft) {
        if (draft == null) {
            throw new IllegalArgumentException("creating a jira issue needs a draft");
        }
        if (draft.source() != source()) {
            throw new IllegalArgumentException("a jira adapter cannot create a "
                    + draft.source().key() + " issue");
        }
        String issueType = draft.issueType() == null || draft.issueType().isBlank()
                ? DEFAULT_ISSUE_TYPE : draft.issueType().trim();
        java.util.Map<String, Object> fields = new java.util.LinkedHashMap<>();
        fields.put("project", Map.of("key", draft.projectRef()));
        fields.put("summary", draft.summary());
        fields.put("issuetype", Map.of("name", issueType));
        if (draft.description() != null && !draft.description().isBlank()) {
            fields.put("description", adfDocument(draft.description()));
        }
        String answer;
        try {
            answer = transport.post(baseUrl + "/rest/api/3/issue", postHeaders(),
                    JSON.writeValueAsString(Map.of("fields", fields)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new ExternalAdapterException(
                    "the jira create body for project '" + draft.projectRef()
                            + "' could not be written");
        }
        if (answer == null) {
            // A create has no issue to be missing; a 404 here is the base URL
            // pointing somewhere that is not Jira, and saying so beats binding
            // the item to nothing.
            throw new ExternalAdapterException("the jira create endpoint at '" + baseUrl
                    + "' answered 404 — the configured base URL does not name a jira site");
        }
        String key;
        try {
            key = JSON.readTree(answer).path("key").asText("");
        } catch (Exception e) {
            throw new ExternalAdapterException(
                    "the jira create answer for project '" + draft.projectRef()
                            + "' is not readable JSON");
        }
        if (key.isBlank()) {
            throw new ExternalAdapterException("the jira create answer for project '"
                    + draft.projectRef() + "' carries no issue key — nothing was bound");
        }
        try {
            ExternalIssueRef created = ExternalIssueRef.of(source(), key);
            formatRef(created); // the grammar re-check: what is returned must read back
            return created;
        } catch (com.wiki4ai.exception.UnmappableExternalRefException e) {
            throw new ExternalAdapterException("jira created '" + key + "' in project '"
                    + draft.projectRef() + "', which is not a jira reference this wiki can"
                    + " bind — the issue exists in the tracker and is not linked here");
        }
    }

    @Override
    public boolean hasCommentWithMarker(ExternalIssueRef ref, String marker) {
        if (marker == null || marker.isBlank()) {
            throw new IllegalArgumentException("a comment marker must not be blank");
        }
        String body = transport.get(
                baseUrl + "/rest/api/3/issue/" + ref.externalId() + "/comment", headers());
        if (body == null) {
            throw new ExternalIssueNotFoundException(formatRef(ref), source().key());
        }
        try {
            // ADF keeps comment text in "text" nodes at any depth; findValuesAsText
            // walks the whole tree, so a marker cannot hide in a nested node.
            return JSON.readTree(body).findValuesAsText("text").stream()
                    .anyMatch(part -> part.contains(marker));
        } catch (Exception e) {
            throw new ExternalAdapterException(
                    "the jira comment list for '" + ref.externalId() + "' is not readable JSON");
        }
    }

    /**
     * Jira Cloud REST v3 takes a comment as an ADF document, not a plain
     * string: one paragraph node per line, text nodes inside. Built with the
     * mapper so the text is escaped, never concatenated.
     */
    private static String adfComment(String text)
            throws com.fasterxml.jackson.core.JsonProcessingException {
        return JSON.writeValueAsString(Map.of("body", adfDocument(text)));
    }

    /**
     * The ADF document itself — one paragraph per line. Both ADF-taking writes
     * of this adapter use it: a comment under {@code body}, an issue description
     * under {@code fields.description}. (WIKI4AI-237 gap A added the second.)
     */
    private static Map<String, Object> adfDocument(String text) {
        List<Map<String, Object>> paragraphs = new java.util.ArrayList<>();
        for (String line : text.split("\n")) {
            paragraphs.add(Map.of("type", "paragraph", "content",
                    List.of(Map.of("type", "text", "text", line))));
        }
        return Map.of("type", "doc", "version", 1, "content", paragraphs);
    }

    private Map<String, String> headers() {
        return Map.of("Authorization", authorizationHeader, "Accept", "application/json");
    }

    private Map<String, String> postHeaders() {
        return Map.of("Authorization", authorizationHeader,
                "Accept", "application/json", "Content-Type", "application/json");
    }
}
