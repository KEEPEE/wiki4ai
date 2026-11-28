package com.wiki4ai.service;

import com.wiki4ai.dto.WorkItemCommentRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.repository.ActorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A state change writes a comment, so the board says who moved a card and why.
 *
 * <h2>The incident this exists for</h2>
 * On 2026-11-18 item 5 moved {@code backlog → ready} at 14:45:56 UTC through a legacy JWT
 * with no {@code actorId}. Nothing else about that write was unusual, which is exactly the
 * problem: the transition rules were satisfied, an event row was appended, and yet two
 * managers lost time on it — Manager 1 called it "nečakane ready", discussed it in
 * comments and asked the owner, and the explanation arrived only as comment id 10. The
 * audit trail could answer "when" and "into what". It could not answer "who" or "why",
 * because the trail is a table of state transitions and the human questions live in the
 * comment thread. Reading a board without the thread means guessing.
 *
 * <h2>Why a comment and not only an event</h2>
 * {@code work_item_events} is append-only and machine-shaped: it carries the actor id when
 * there is one and a payload when the writer chose to fill it. It is the right place for
 * the fact and the wrong place for the sentence. The comment is what an agent reads first,
 * what the inbox of every actor of the item already carries (WIKI4AI-125 streams comments
 * of items the actor owns or holds), and what a human searching the item finds in order.
 * The event stays exactly as it was — this class adds the thread entry beside it, it does
 * not move the fact into the thread or replace the trail.
 *
 * <h2>Why the reason is optional here and required on a release</h2>
 * {@link WorkItemReleaseService} refuses an empty reason with 400, and that is right: an
 * item returning to the pool without a reason tells the next holder nothing, and the
 * release is a request whose whole point is that sentence. A state change is different.
 * Most of them are bookkeeping the caller has already explained elsewhere, and refusing a
 * legal transition because a field was left out would turn a convenience into a new
 * required parameter on the hottest endpoint in the coordination layer. So the reason is
 * optional, and its absence is recorded as {@value #NO_REASON_TEXT} rather than invented.
 * Writing "moved as part of the plan" on somebody's behalf would be putting words in the
 * thread that nobody said — the same lie as a stripped reason, only quieter.
 *
 * <h2>The author, including the case with no actor</h2>
 * The comment is authored by the actor that made the change, which is the common case and
 * needs no explanation. A legacy JWT has no actor, and the card is explicit that such a
 * change must still be recorded — as {@code používateľ <user> (bez actora)}, not as a blank.
 * That is why this class writes through
 * {@link WorkItemCommentService#createInternal} instead of the public door: the public door
 * refuses an unattributed comment, and it should, because an unattributed comment typed by
 * hand is unaccountable text. Here the author is an argument, so naming nobody is a
 * decision made in code and stated in the text, not an omission.
 *
 * <h2>What a refused comment does to the change</h2>
 * The comment goes through the same secret guard as any other (WIKI4AI-234). If a
 * caller-supplied reason carries a vault value, the guard throws, the transaction rolls
 * back and the state does not change. That is deliberate and it is the same choice the
 * release makes: a change that landed while its own explanation was rejected would leave a
 * board whose thread contradicts it, and dropping the reason to let the change through
 * would be the quieter version of the same lie. The caller sees the guard's 422 and sends a
 * reason that does not carry a secret.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkItemStatusCommentService {

    /** Recorded when the caller sent no reason. Never a made-up sentence. */
    public static final String NO_REASON_TEXT = "bez dôvodu";

    /** Payload keys of the automatic comment. Stable names, part of what agents read. */
    public static final String FROM_STATUS_FIELD = "from_status";
    public static final String TO_STATUS_FIELD = "to_status";
    public static final String REASON_FIELD = "reason";
    public static final String CHANGED_BY_ACTOR_FIELD = "changed_by_actor_id";
    public static final String CHANGED_BY_HANDLE_FIELD = "changed_by_handle";
    public static final String CHANGED_BY_USERNAME_FIELD = "changed_by_username";

    /**
     * WIKI4AI-249 delta: until when the lease of a claim is held, ISO 8601 with 'Z'.
     * The card's wording from the director (D-113) names the two facts the comment
     * must carry — <em>who</em> claimed and <em>until when</em> the lease is held.
     * The who arrived with the first layer (!89); this key is the when. It appears
     * only on the comment of a claim, because a claim is the transition that starts
     * a lease — other status changes hold nothing and carry no expiry. The value is
     * supplied by the caller from the claimed row, the same instant the claim
     * response returns as {@code leaseExpiresAt}; this class never recomputes it,
     * so the thread and the response cannot disagree about the lease.
     */
    public static final String LEASE_EXPIRES_AT_UTC_FIELD = "lease_expires_at_utc";

    /**
     * WIKI4AI-263: marks the automatic {@code result} comment of an admin close from
     * 'ready'. A reader who finds it asks "who wrote this result nobody reviewed?" — this
     * key answers without opening the audit trail.
     */
    public static final String ADMIN_CLOSE_FIELD = "admin_close";

    private final WorkItemCommentService workItemCommentService;
    private final ActorRepository actorRepository;

    /**
     * Append the thread entry for a state change that actually happened.
     *
     * @param workItemId  the item whose state changed
     * @param fromStatus  the state before the transition
     * @param toStatus    the state after it
     * @param actorId     the actor that made the change, or {@code null} for a caller with
     *                    no actor (a legacy JWT); the comment then names the user instead
     * @param username    the authenticated account, used for the guard and for the
     *                    no-actor wording
     * @param projectId   the project the item belongs to, already resolved by the caller
     * @param reason      why the change was made; {@code null} or blank records
     *                    {@value #NO_REASON_TEXT}
     */
    public void recordStatusChange(Long workItemId, String fromStatus, String toStatus,
                                   Long actorId, String username, Long projectId, String reason) {
        recordStatusChange(workItemId, fromStatus, toStatus, actorId, username, projectId, reason, null);
    }

    /**
     * The same thread entry, with payload keys that only some transitions add.
     *
     * <p>WIKI4AI-249 introduced the second form for exactly one reason: the claim
     * comment must say until when the lease is held, and no other status change
     * has a lease to name. {@code extraPayload} is appended after the stable keys
     * and may not touch them — the existing keys are what 216 defined and what
     * agents already read, and D-85 keeps them byte-identical. A caller that has
     * nothing extra to say calls the seven-argument form and gets exactly the
     * comment 216 wrote.
     */
    public void recordStatusChange(Long workItemId, String fromStatus, String toStatus,
                                   Long actorId, String username, Long projectId, String reason,
                                   Map<String, Object> extraPayload) {
        String handle = actorId == null ? null
                : actorRepository.findById(actorId).map(Actor::getHandle).orElse(null);
        String who = describe(actorId, handle, username);
        String why = (reason == null || reason.isBlank()) ? NO_REASON_TEXT : reason.trim();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(FROM_STATUS_FIELD, fromStatus);
        payload.put(TO_STATUS_FIELD, toStatus);
        payload.put(REASON_FIELD, why);
        if (actorId != null) {
            payload.put(CHANGED_BY_ACTOR_FIELD, actorId);
        }
        if (handle != null) {
            payload.put(CHANGED_BY_HANDLE_FIELD, handle);
        }
        if (actorId == null && username != null) {
            payload.put(CHANGED_BY_USERNAME_FIELD, username);
        }
        if (extraPayload != null) {
            for (Map.Entry<String, Object> entry : extraPayload.entrySet()) {
                // The stable keys belong to 216; an extra map may add, never shadow.
                if (payload.containsKey(entry.getKey())) {
                    throw new IllegalArgumentException(
                            "extraPayload must not redefine the stable status-comment key '"
                                    + entry.getKey() + "'");
                }
                payload.put(entry.getKey(), entry.getValue());
            }
        }

        workItemCommentService.createInternal(workItemId, WorkItemCommentRequestDTO.builder()
                .kind(WorkItemCommentContract.KIND_STATUS)
                .body("Status changed '" + fromStatus + "' → '" + toStatus + "' by " + who
                        + ". Reason: " + why)
                .payload(payload)
                .build(), username, actorId, projectId);

        log.debug("work_item_comments: automatic status comment item={} {}->{} author={}",
                workItemId, fromStatus, toStatus, actorId);
    }

    /**
     * WIKI4AI-263: the automatic {@code result} comment that lets an ADMIN close an
     * epic-like item straight from {@code ready} in one call.
     *
     * <h2>The incident</h2>
     * MyHood, 2026-11-24: an epic sat in {@code ready} with a dozen cards depending on
     * it. Closing it meant the full ritual — move to review, write a result comment by
     * hand, move to done — while the invariant of WIKI4AI-150 ({@code done} requires a
     * {@code result}) and the transition table ({@code ready → done} is not a legal
     * edge) each refused a shortcut. The cards waited on an epic whose work was already
     * finished, and the ceremony of closing added nothing the board did not already know.
     *
     * <h2>What this comment is</h2>
     * The invariant is not waived — it is <b>satisfied by the system</b>. An admin close
     * writes the result the caller did not write, naming who closed, from which state,
     * and why (the caller's {@code reason}, or {@value #NO_REASON_TEXT} — never an
     * invented sentence). The payload carries the {@code result} contract
     * ({@code where}/{@code next}/{@code artifacts}) plus {@link #ADMIN_CLOSE_FIELD}, so
     * the thread says plainly that this result is automatic and who ordered it. The
     * comment goes through {@link WorkItemCommentService#createInternal}, so the secret
     * guard of WIKI4AI-234 applies to the reason exactly as it does to the automatic
     * status comment: a reason carrying a vault value rolls the whole close back.
     *
     * <p>Called only when the item has no {@code result} comment yet — an item that
     * already has one keeps its own, and this method is never reached.
     */
    public void recordAdminCloseResult(Long workItemId, Long actorId, String username,
                                       Long projectId, String reason) {
        String handle = actorId == null ? null
                : actorRepository.findById(actorId).map(Actor::getHandle).orElse(null);
        String who = describe(actorId, handle, username);
        String why = (reason == null || reason.isBlank()) ? NO_REASON_TEXT : reason.trim();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("where", "closed 'ready' → 'done' by " + who
                + " without a review pass (WIKI4AI-263 admin close)");
        payload.put("next", "no further work on this item; cards depending on it unlock"
                + " on the next gate read");
        payload.put("artifacts", java.util.List.of());
        payload.put(REASON_FIELD, why);
        payload.put(ADMIN_CLOSE_FIELD, true);
        if (actorId != null) {
            payload.put(CHANGED_BY_ACTOR_FIELD, actorId);
        }
        if (handle != null) {
            payload.put(CHANGED_BY_HANDLE_FIELD, handle);
        }
        if (actorId == null && username != null) {
            payload.put(CHANGED_BY_USERNAME_FIELD, username);
        }

        workItemCommentService.createInternal(workItemId, WorkItemCommentRequestDTO.builder()
                .kind(WorkItemCommentContract.KIND_RESULT)
                .body("Result recorded automatically: " + who + " closed this item from"
                        + " 'ready' directly to 'done' (WIKI4AI-263). Reason: " + why)
                .payload(payload)
                .build(), username, actorId, projectId);

        log.debug("work_item_comments: automatic admin-close result comment item={} author={}",
                workItemId, actorId);
    }

    /**
     * How the thread names whoever made the change.
     *
     * <p>Three answers, and the difference between the last two is the whole point of the
     * card: an actor is named by its handle because that is what an agent recognises, an
     * actor id with no resolvable handle is named by its id because a number is still
     * accountable, and a caller with no actor is named as a user <em>and says so</em> —
     * "(bez actora)" is what tells the next reader that this write came through a legacy
     * token, which is the fact that cost two managers an afternoon to rediscover.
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
