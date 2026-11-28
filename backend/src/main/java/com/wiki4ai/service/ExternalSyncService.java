package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.exception.ExternalAdapterException;
import com.wiki4ai.exception.ExternalIssueNotFoundException;
import com.wiki4ai.exception.UnmappableExternalRefException;
import com.wiki4ai.external.ExternalIssueAdapter;
import com.wiki4ai.external.ExternalIssueRef;
import com.wiki4ai.external.ExternalIssueSnapshot;
import com.wiki4ai.external.ExternalRefSyntax;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.live.ExternalAdapterRegistry;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * WIKI4AI-231 MR3: the sync engine — the write half of the card. A work item
 * in {@code done} whose {@code externalRef} names a tracker issue moves that
 * issue to the status the project's {@code ExternalStatusMapping} prescribes
 * (never a hardcoded "Done"), and the item's latest {@code result} comment is
 * carried to the tracker as one comment.
 *
 * <h2>Idempotent by reading the tracker, not by keeping a watermark</h2>
 * Before writing, the engine reads the tracker's own state: the status is
 * only transitioned when it differs from the mapped target, and the comment
 * is only posted when no tracker comment carries the item's marker line
 * ({@link #commentMarker}). A second run therefore produces zero writes —
 * proven by ExternalSyncServiceTest. No local watermark table, no migration:
 * the tracker is the authority on what it already holds.
 *
 * <h2>Failures are outcomes, never swallowed</h2>
 * Every bound item yields exactly one {@link ExternalSyncOutcome}. An
 * unaddressable ref, an unconfigured tracker, a missing issue, an unmapped
 * wiki state and a tracker error are each named rows with the tracker-side
 * raw value where one exists. The engine does not retry silently; the sweep
 * logs each failure and the drift surface keeps showing it.
 *
 * <h2>Reads of wiki4ai only</h2>
 * This class never writes a wiki4ai comment or status — the transfer reads
 * the thread and writes only to the tracker. {@code GET /work-items/{id}/comments}
 * stays byte-identical.
 */
@Service
public class ExternalSyncService {

    /** One terminal outcome per bound work item per sync run. */
    public enum Outcome {
        /** Status and comment both written this run. */
        SYNCED,
        /** Tracker already holds target status and the marker comment: zero writes. */
        IN_SYNC,
        /** The ref matches no adapter grammar, or no project mapping names a target. */
        UNMAPPABLE_REF,
        /** The wiki state has no entry in the project's mapping — nothing was written. */
        UNMAPPED_WIKI_STATUS,
        /** The ref parses but the tracker has no such issue. */
        ISSUE_NOT_FOUND,
        /** The tracker for this ref's source is not configured. */
        TRACKER_UNCONFIGURED,
        /** The tracker refused or was unreachable — named, not swallowed. */
        TRACKER_ERROR,
        /** The done item carries no result comment, so there is nothing to transfer. */
        RESULT_COMMENT_MISSING
    }

    /** The report row for one bound item. {@code detail} carries the tracker's raw words. */
    public record ExternalSyncOutcome(Long workItemId, String externalRef,
                                      Outcome outcome, String detail) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final WorkItemRepository workItemRepository;
    private final WorkItemCommentRepository workItemCommentRepository;
    private final ExternalAdapterRegistry adapters;

    public ExternalSyncService(WorkItemRepository workItemRepository,
                               WorkItemCommentRepository workItemCommentRepository,
                               ExternalAdapterRegistry adapters) {
        this.workItemRepository = workItemRepository;
        this.workItemCommentRepository = workItemCommentRepository;
        this.adapters = adapters;
    }

    /** Deterministic entry point — what the sweep and the tests call. */
    public List<ExternalSyncOutcome> syncDoneItems() {
        List<ExternalSyncOutcome> outcomes = new ArrayList<>();
        for (WorkItem item : workItemRepository
                .findByStatusOrderByCreatedAtDesc(WorkItem.STATUS_DONE)) {
            String ref = item.getExternalRef();
            if (ref == null || ref.isBlank()) {
                // Unbound: there is no external issue to write to, and no write
                // is attempted — the same reading the drift surface gives.
                continue;
            }
            outcomes.add(syncDoneItem(item, ref));
        }
        return outcomes;
    }

    /** One item, one outcome. Never throws: every failure family becomes a row. */
    public ExternalSyncOutcome syncDoneItem(WorkItem item, String ref) {
        ExternalSource source = ExternalRefSyntax.sourceOf(ref);
        if (source == null) {
            return outcome(item, ref, Outcome.UNMAPPABLE_REF,
                    "no adapter grammar matches '" + ref + "' — the binding cannot be addressed");
        }
        ExternalIssueAdapter adapter;
        try {
            adapter = adapters.adapterFor(source, item.getProjectId());
        } catch (ExternalAdapterException e) {
            return outcome(item, ref, Outcome.TRACKER_UNCONFIGURED, e.getMessage());
        }
        ExternalIssueRef parsed;
        try {
            parsed = adapter.parseRef(ref);
        } catch (UnmappableExternalRefException e) {
            return outcome(item, ref, Outcome.UNMAPPABLE_REF, e.getMessage());
        }
        ExternalIssueSnapshot snapshot;
        try {
            snapshot = adapter.find(parsed);
        } catch (ExternalIssueNotFoundException e) {
            return outcome(item, ref, Outcome.ISSUE_NOT_FOUND, e.getMessage());
        } catch (ExternalAdapterException e) {
            return outcome(item, ref, Outcome.TRACKER_ERROR, e.getMessage());
        }

        ExternalIssueAdapter.StatusComparison comparison =
                adapter.compareStatus(item.getStatus(), snapshot.status());
        String target = comparison.mappedExternalStatus();
        if (target == null) {
            return outcome(item, ref, Outcome.UNMAPPED_WIKI_STATUS,
                    "the project mapping has no external status for wiki state '"
                            + item.getStatus() + "'; the tracker reports '"
                            + comparison.externalRaw() + "' — nothing was written");
        }

        String statusNote;
        if (comparison.match() == ExternalIssueAdapter.StatusMatch.IN_SYNC) {
            statusNote = "already '" + target + "'";
        } else {
            try {
                adapter.transitionTo(parsed, target);
                statusNote = "moved to '" + target + "'";
            } catch (ExternalAdapterException e) {
                return outcome(item, ref, Outcome.TRACKER_ERROR,
                        "the transition to '" + target + "' failed: " + e.getMessage());
            }
        }

        String resultText = renderResultComment(item.getId());
        if (resultText == null) {
            return outcome(item, ref, Outcome.RESULT_COMMENT_MISSING,
                    "status " + statusNote + "; the item carries no 'result' comment to transfer");
        }
        String marker = commentMarker(item.getId());
        boolean alreadyCarried;
        try {
            alreadyCarried = adapter.hasCommentWithMarker(parsed, marker);
        } catch (ExternalAdapterException e) {
            return outcome(item, ref, Outcome.TRACKER_ERROR,
                    "reading the tracker's comments failed: " + e.getMessage());
        }
        String commentNote;
        if (alreadyCarried) {
            commentNote = "comment already carried";
        } else {
            try {
                adapter.addComment(parsed, resultText + "\n" + marker);
                commentNote = "comment carried";
            } catch (ExternalAdapterException e) {
                return outcome(item, ref, Outcome.TRACKER_ERROR,
                        "posting the comment failed: " + e.getMessage());
            }
        }
        if (comparison.match() == ExternalIssueAdapter.StatusMatch.IN_SYNC && alreadyCarried) {
            return outcome(item, ref, Outcome.IN_SYNC,
                    "no write needed: status '" + target + "', marker comment present");
        }
        // The tracker's raw status stays readable in the report even when the
        // mapping placed it — an unknown value that still moved is a fact.
        String rawNote = comparison.externalRaw().equals(target)
                ? "" : " (tracker had reported '" + comparison.externalRaw() + "')";
        return outcome(item, ref, Outcome.SYNCED,
                "status " + statusNote + rawNote + "; " + commentNote);
    }

    /**
     * The marker line appended to every carried comment. Deterministic per
     * item, so a repeated run recognises its own previous transfer through the
     * tracker's own comment list.
     */
    public static String commentMarker(Long workItemId) {
        return "[wiki4ai-result work-item-" + workItemId + "]";
    }

    /** The latest {@code result} comment rendered to text: body plus where/next/artifacts. */
    private String renderResultComment(Long workItemId) {
        List<WorkItemComment> results = workItemCommentRepository
                .findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(
                        workItemId, WorkItemComment.KIND_RESULT);
        if (results.isEmpty()) {
            return null;
        }
        WorkItemComment latest = results.get(results.size() - 1);
        StringBuilder text = new StringBuilder(latest.getBody());
        String payload = latest.getPayload();
        if (payload != null && !payload.isBlank()) {
            try {
                JsonNode node = JSON.readTree(payload);
                appendField(text, "where", node.path("where").asText(""));
                appendField(text, "next", node.path("next").asText(""));
                List<String> artifacts = new ArrayList<>();
                node.path("artifacts").forEach(item -> artifacts.add(item.asText("")));
                if (!artifacts.isEmpty()) {
                    text.append("\nartifacts: ").append(String.join(", ", artifacts));
                }
            } catch (Exception e) {
                // An unreadable payload must not lose the body — the comment
                // says so instead of dropping the structured part silently.
                text.append("\n(the structured payload could not be read)");
            }
        }
        return text.toString();
    }

    private static void appendField(StringBuilder text, String name, String value) {
        if (value != null && !value.isBlank()) {
            text.append('\n').append(name).append(": ").append(value);
        }
    }

    private static ExternalSyncOutcome outcome(WorkItem item, String ref,
                                               Outcome outcome, String detail) {
        return new ExternalSyncOutcome(item.getId(), ref, outcome, detail);
    }
}
