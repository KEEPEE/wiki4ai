package com.wiki4ai.service;

import com.wiki4ai.dto.WorkItemClaimDTO;
import com.wiki4ai.dto.WorkItemCommentRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.repository.ActorRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A held work item goes back to the pool <b>with a comment naming who gave it back
 * and why</b> (WIKI4AI-215).
 *
 * <h2>Why a second service instead of one method in {@link WorkItemService}</h2>
 * The release needs two writes that belong to two different aggregates: the claim
 * triple on {@code work_items} (WorkItemService) and a row in
 * {@code work_item_comments} (WorkItemCommentService). WorkItemCommentService already
 * depends on WorkItemService — it calls back into it for access checks — so injecting
 * the comment service into WorkItemService would create a bean cycle. This bean sits
 * above both, depends on each of them once, and its {@code @Transactional} method puts
 * the two writes in the transaction the caller actually wants: a release that produced
 * no comment would be an unexplained disappearance from the board, and a comment about
 * a release that never happened would be a false fact.
 *
 * <h2>Order of the two writes is not arbitrary</h2>
 * The state change runs first. Every rejection the release can get (no actor, not the
 * holder, nothing held, row moved under the request) therefore happens before a single
 * character is written to the comment thread: a refused release leaves no trace, which
 * is the same rule the claim follows (a lost race appends no {@code claimed} event).
 *
 * <h2>Why the reason is required</h2>
 * A release without a reason is the failure mode this card exists to prevent. An item
 * that silently returns to {@code ready} tells the next agent nothing: was it
 * abandoned, blocked, finished elsewhere, or handed over on purpose? The pool is
 * shared, so the answer has to travel with the item. An empty reason is <b>400</b>,
 * not a default text — inventing "released" would be writing a sentence nobody said.
 *
 * <h2>What happens if the comment is refused</h2>
 * The comment goes through the normal comment path, including the secret guard of
 * WIKI4AI-234. If the reason contains something the guard rejects, the whole release
 * rolls back and the item stays held. That is deliberate: rolling back only the
 * comment would leave the item released with a comment thread that claims otherwise,
 * and silently stripping the reason from the comment would be the same lie in a
 * milder form. The caller sees the guard's 422 and re-sends a reason that does not
 * carry a secret.
 */
@Service
@RequiredArgsConstructor
public class WorkItemReleaseService {

    private final WorkItemService workItemService;
    private final WorkItemCommentService workItemCommentService;
    private final ActorRepository actorRepository;

    /**
     * Release one held item and record the release.
     *
     * @param workItemId the item the caller holds
     * @param reason     why it is being handed back; blank or null is 400
     * @param username   authenticated principal
     * @return the claim triple after the release — three nulls, because nothing is
     *         held any more
     */
    @Transactional
    public WorkItemClaimDTO release(Long workItemId, String reason, String username) {
        if (reason == null || reason.isBlank()) {
            throw new BadRequestException(
                    "A release must carry a reason: an item that returns to 'ready' without one tells the "
                            + "next holder nothing about why it is free. Send {\"reason\": \"...\"}.");
        }

        WorkItemService.ReleaseOutcome outcome = workItemService.releaseWorkItem(workItemId, username);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("released_by_actor_id", outcome.holderActorId());
        payload.put("previous_status", outcome.fromStatus());
        payload.put("reason", reason.trim());
        String handle = actorRepository.findById(outcome.holderActorId())
                .map(Actor::getHandle)
                .orElse(null);
        if (handle != null) {
            payload.put("released_by_handle", handle);
        }

        String who = handle == null ? "actor " + outcome.holderActorId() : "`" + handle + "`";
        workItemCommentService.create(workItemId, WorkItemCommentRequestDTO.builder()
                .kind("status")
                .body("Released by its holder " + who + ": '" + outcome.fromStatus() + "' is back in the "
                        + "pool as 'ready'. Reason: " + reason.trim())
                .payload(payload)
                .build(), username);

        return outcome.triple();
    }
}
