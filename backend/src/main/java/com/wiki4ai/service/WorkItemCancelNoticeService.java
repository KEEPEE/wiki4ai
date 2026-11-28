package com.wiki4ai.service;

import com.wiki4ai.model.Actor;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A refused retirement still warns the agent that holds the item (WIKI4AI-237 §4).
 *
 * <h2>The sentence of the card this exists for</h2>
 * "bežiacu položku nemožno umlčať — agent je varovaný". The retirement itself is refused
 * with 409 {@code CANCEL_REQUIRES_RELEASE}: an item an agent is holding is not taken away
 * from under it by somebody else's cancel, because the claim triple, the lease and the
 * work in progress belong to the holder, and the release door
 * ({@code POST /work-items/{id}/release}) is the one that states a reason and records the
 * release. What the refusal must never be is <em>silent</em>. Without this class the
 * holder learns that its item was targeted only by accident — the item is still there,
 * still its own, and the only trace of the attempt is in the caller's HTTP response.
 *
 * <h2>The one event row that describes a change that did not happen</h2>
 * Every other kind in {@code work_item_events} records something that occurred. This one
 * records an attempt that was refused, and that is what makes it the only row in the
 * coordination layer written in its <b>own</b> transaction
 * ({@link Propagation#REQUIRES_NEW}). The caller's transaction ends on the 409 and is
 * rolled back; a row written inside it would vanish with it, and the guarantee would be
 * exactly as silent as having no code at all. Suspending the outer transaction, writing
 * one row and committing it is the only shape that survives its own refusal.
 *
 * <p>The cost is stated rather than hidden: the row can exist while the item is
 * untouched, which is the point, and it cannot be undone by the rollback. Nothing else in
 * the application writes with {@code REQUIRES_NEW}; this is the place that needs it and
 * the reason it is confined to this one bean instead of becoming a pattern.</p>
 *
 * <h2>Who the row is addressed to</h2>
 * The holder, in {@code actor_id} — the same convention WIKI4AI-220 established for
 * {@code overlap}, where the event naming an actor is the one that actor is owed, not the
 * one that actor caused. The actor that attempted the retirement is named in the payload
 * under the keys the status comment already uses, so "who did this to me" has one answer
 * shape across the coordination layer.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkItemCancelNoticeService {

    /** Payload key: the reason the retirement was asked for, verbatim. */
    public static final String CANCEL_REASON_FIELD = "cancel_reason";

    /** Payload key: the state the item is in, so the holder sees it was not moved. */
    public static final String ITEM_STATUS_FIELD = "item_status";

    /** Payload key: who attempted the retirement (the actor, when the caller has one). */
    public static final String REQUESTED_BY_ACTOR_FIELD = "requested_by_actor_id";

    /** Payload key: the handle of whoever attempted it, when it resolves to an actor. */
    public static final String REQUESTED_BY_HANDLE_FIELD = "requested_by_handle";

    /** Payload key: the account, used when the caller carries no actor (a legacy JWT). */
    public static final String REQUESTED_BY_USERNAME_FIELD = "requested_by_username";

    private final WorkItemEventService workItemEventService;
    private final ActorRepository actorRepository;

    /**
     * Write the warning row and commit it on its own.
     *
     * @param workItemId          the item somebody tried to retire
     * @param holderActorId       the actor holding it — the one being warned. A caller
     *                            that cannot name one (a held row with no assignee) does
     *                            not call this method: an event addressed to nobody is
     *                            unreadable in every stream.
     * @param itemStatus          the state the item is in ({@code claimed} or
     *                            {@code running}); it is unchanged by the refusal and the
     *                            payload says so
     * @param requestedByActorId  the actor attempting the retirement, or null
     * @param username            the authenticated account behind the attempt
     * @param reason              the reason the caller gave for the retirement
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void warnCancelRequested(Long workItemId, Long holderActorId, String itemStatus,
                                    Long requestedByActorId, String username, String reason) {
        if (workItemId == null || holderActorId == null) {
            return;
        }
        String handle = actorRepository.findById(holderActorId).map(Actor::getHandle).orElse(null);
        String requesterHandle = requestedByActorId == null ? null
                : actorRepository.findById(requestedByActorId).map(Actor::getHandle).orElse(null);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(ITEM_STATUS_FIELD, itemStatus);
        if (reason != null && !reason.isBlank()) {
            payload.put(CANCEL_REASON_FIELD, reason.trim());
        }
        if (requestedByActorId != null) {
            payload.put(REQUESTED_BY_ACTOR_FIELD, requestedByActorId);
        }
        if (requesterHandle != null) {
            payload.put(REQUESTED_BY_HANDLE_FIELD, requesterHandle);
        }
        if (requestedByActorId == null && username != null) {
            payload.put(REQUESTED_BY_USERNAME_FIELD, username);
        }

        workItemEventService.record(workItemId, holderActorId, WorkItemEvent.EVENT_CANCEL_REQUESTED,
                null, null, payload);

        log.info("cancel_requested: item={} holder={} requested_by={}",
                workItemId, handle != null ? handle : holderActorId,
                requesterHandle != null ? requesterHandle : username);
    }
}
