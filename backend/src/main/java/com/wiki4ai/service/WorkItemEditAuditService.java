package com.wiki4ai.service;

import com.wiki4ai.dto.WorkItemCommentRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * An edit of a field writes an audit row and a thread entry (WIKI4AI-237 §3).
 *
 * <h2>The hole this closes</h2>
 * Before this class existed, the trail answered "who moved this card and when" and
 * answered nothing about a human who renamed it, re-prioritised it or re-pointed its
 * external reference. WIKI4AI-145 wrote that omission into its own javadoc — "an update
 * that changes only the title, the body or the labels records nothing" — and 145 was
 * right about one half of it: this table is a timeline of a state, and a rename is not a
 * state change. It was wrong about the consequence, because the card asks a different
 * question: <em>kto, kedy, čo, prečo</em>. A stack that a human can reorder and retype
 * has to say who retyped what, whether or not a state moved.
 *
 * <h2>Two records, because they answer to different readers</h2>
 * The event row is the machine-shaped fact: {@code actor_id} is who edited, the payload
 * names the fields and carries the reason. The comment is the sentence a human and the
 * holding agent read: it is what puts the edit into the item's thread, and — because the
 * inbox's {@code comment} stream is "comments of items I created or hold" — it is what
 * reaches the agent working on the item without that agent having to poll the item.
 * The status comment of WIKI4AI-216 established exactly this pair for transitions; an
 * edit gets the same pair, with field names where a transition has a status pair.
 *
 * <h2>Why the comment never quotes a value</h2>
 * Every comment goes through the secret guard of WIKI4AI-234, and a guard that rejects a
 * comment rolls the whole edit back. An automatic comment that quoted the item's own new
 * title or body would therefore let the item's content decide whether the edit is
 * allowed: paste a token-shaped string into a description and the rename starts failing
 * with 422 on a field the caller never touched. The comment names the fields and states
 * the reason; it never copies the values. The event payload is not behind that guard, so
 * it may carry the short scalar pairs — see the next heading for which ones.
 *
 * <h2>Which values the payload carries, and which it does not</h2>
 * {@code title}, {@code priority}, {@code externalRef} and {@code parentId} are bounded,
 * single-line and the four the next reader actually asks about ("what was it called
 * before", "what is it linked to now"). {@code body}, {@code labels} and {@code touches}
 * are not: a body is unbounded text, and copying it into a second table would duplicate
 * the item's whole prose into an append-only trail that no retention rule reaches, while
 * answering a question nobody asks. Those three are recorded by name. The current values
 * of all seven are one GET away; their history is what the trail is for, and for the
 * three text fields the honest answer is "this field changed, at this time, by this
 * actor, for this reason".
 *
 * <h2>What is not recorded</h2>
 * A request that sends a field its item already holds. The audit answers what became
 * different, not what was transmitted, and a trail padded with no-op rows makes the rows
 * that matter harder to find.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkItemEditAuditService {

    /** Payload key: the names of the fields whose value this edit changed. */
    public static final String FIELDS_FIELD = "fields";

    /** Payload key: the short before/after pairs, for the fields that carry values. */
    public static final String CHANGES_FIELD = "changes";

    /** Payload key of one change's previous value. */
    public static final String FROM_FIELD = "from";

    /** Payload key of one change's new value. */
    public static final String TO_FIELD = "to";

    /**
     * Payload key: the state the item was in while it was edited. Not a transition —
     * there is no {@code from_status}/{@code to_status} pair here, and an agent that
     * sees {@code fields_changed} must not read one. The state is named once, so an
     * edit made under a live claim is recognisable as such.
     */
    public static final String STATUS_FIELD = "status";

    /**
     * The fields whose before/after the payload carries. Bounded, single-line values;
     * the reasoning is in the class comment.
     */
    private static final Set<String> VALUES_RECORDED = Set.of("title", "priority", "externalRef", "parentId");

    private final WorkItemEventService workItemEventService;
    private final WorkItemCommentService workItemCommentService;
    private final ActorRepository actorRepository;

    /**
     * One field whose value this edit changed.
     *
     * @param field the request name of the field ({@code title}, {@code body},
     *              {@code priority}, {@code labels}, {@code touches},
     *              {@code externalRef}, {@code parentId})
     * @param from  the value before, or null when it had none
     * @param to    the value after, or null when the edit cleared it
     */
    public record FieldChange(String field, String from, String to) {
    }

    /**
     * Append the audit row and the thread entry for an edit that changed at least one
     * field.
     *
     * <p>Runs in the caller's transaction: the audit of a change and the change itself
     * commit together or not at all, which is the rule WIKI4AI-145 set for every row of
     * this table and this class does not loosen.
     *
     * @param workItemId the item that was edited
     * @param changes    the fields whose value actually changed, in request order
     * @param actorId    the actor that made the edit, or null for a caller with no actor
     * @param username   the authenticated account, for the no-actor wording and the guard
     * @param projectId  the item's project, already resolved by the caller
     * @param reason     why the edit was made; may be null
     * @param status     the state the item is in after the edit
     */
    public void recordEdit(Long workItemId, List<FieldChange> changes, Long actorId, String username,
                           Long projectId, String reason, String status) {
        if (changes == null || changes.isEmpty()) {
            return;
        }
        String handle = actorId == null ? null
                : actorRepository.findById(actorId).map(Actor::getHandle).orElse(null);
        String who = describe(actorId, handle, username);

        List<String> names = new ArrayList<>(changes.size());
        Map<String, Object> pairs = new LinkedHashMap<>();
        for (FieldChange change : changes) {
            names.add(change.field());
            if (VALUES_RECORDED.contains(change.field())) {
                Map<String, Object> pair = new LinkedHashMap<>();
                pair.put(FROM_FIELD, change.from());
                pair.put(TO_FIELD, change.to());
                pairs.put(change.field(), pair);
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(FIELDS_FIELD, names);
        if (!pairs.isEmpty()) {
            payload.put(CHANGES_FIELD, pairs);
        }
        if (status != null) {
            payload.put(STATUS_FIELD, status);
        }
        if (reason != null && !reason.isBlank()) {
            payload.put(WorkItemStatusCommentService.REASON_FIELD, reason.trim());
        }
        if (actorId != null) {
            payload.put(WorkItemStatusCommentService.CHANGED_BY_ACTOR_FIELD, actorId);
        }
        if (handle != null) {
            payload.put(WorkItemStatusCommentService.CHANGED_BY_HANDLE_FIELD, handle);
        }
        if (actorId == null && username != null) {
            payload.put(WorkItemStatusCommentService.CHANGED_BY_USERNAME_FIELD, username);
        }

        workItemEventService.record(workItemId, actorId, WorkItemEvent.EVENT_FIELDS_CHANGED,
                null, null, payload);

        // The sentence beside the fact. Field names and the reason only — never the
        // values, for the reason stated on the class comment.
        StringBuilder body = new StringBuilder("Fields changed: ")
                .append(String.join(", ", names))
                .append(" by ").append(who).append('.');
        body.append(" Reason: ")
                .append(reason == null || reason.isBlank()
                        ? WorkItemStatusCommentService.NO_REASON_TEXT : reason.trim())
                .append('.');

        workItemCommentService.createInternal(workItemId, WorkItemCommentRequestDTO.builder()
                .kind(WorkItemCommentContract.KIND_NOTE)
                .body(body.toString())
                .payload(payload)
                .build(), username, actorId, projectId);

        log.debug("work_item_events: fields_changed item={} actor={} fields={}",
                workItemId, actorId, names);
    }

    /**
     * How the audit names whoever made the edit — the same three answers and the same
     * "(bez actora)" honesty as {@code WorkItemStatusCommentService}, because a write
     * that cannot name its author is the incident that card was filed about.
     */
    private String describe(Long actorId, String handle, String username) {
        if (handle != null) {
            return "`" + handle + "`";
        }
        if (actorId != null) {
            return "actor " + actorId;
        }
        return "používateľ " + (username == null || username.isBlank() ? "(unknown)" : username)
                + " (bez actora)";
    }
}
