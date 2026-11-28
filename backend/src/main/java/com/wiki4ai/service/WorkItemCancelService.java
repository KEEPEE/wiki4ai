package com.wiki4ai.service;

import com.wiki4ai.dto.WorkItemCancelRequestDTO;
import com.wiki4ai.dto.WorkItemDTO;
import com.wiki4ai.dto.WorkItemRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemDependency;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemDependencyRepository;
import com.wiki4ai.repository.WorkItemRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Deliberate retirement of a work item (WIKI4AI-237 §4, "vyradenie").
 *
 * <p>The state itself is not new — {@code cancelled} is V20's side state and the
 * transition rules already allow it. What this service adds is the card's three
 * guarantees around it:
 * <ol>
 *   <li><b>A reason is mandatory.</b> The plain status-change endpoint keeps the
 *       reason optional (WIKI4AI-216's reasoning still holds there); retirement
 *       without a sentence is the hole the card names, so this door refuses a
 *       blank one with 400.</li>
 *   <li><b>A running item cannot be retired quietly.</b> {@code claimed} and
 *       {@code running} are refused with 409 {@value #CANCEL_REQUIRES_RELEASE}:
 *       the agent holding the item releases it first. The transition table would
 *       legally allow the move; the card forbids it anyway, and this is the one
 *       place that knows the difference.</li>
 *   <li><b>The items waiting for the retired one get an explicit choice</b> —
 *       {@code keep} (drop the edges), {@code cancel} (retire them too, same
 *       reason), {@code redirect} (re-point the edges at another item, cycle
 *       checked by the same WIKI4AI-236 guard that checks every new edge).</li>
 * </ol>
 *
 * <p>Everything that mutates the item itself goes through
 * {@link WorkItemService#updateWorkItem} — the events, the automatic status
 * comment, the optimistic locking and the visibility rules stay exactly where
 * they were (D-85: the update path is reused, not forked). Only the dependency
 * edges are touched here, because no other layer owns them.
 *
 * <p>Access: the card's §6 — managing the stack is owner/ADMIN or an actor with
 * at least {@code planner} (the 228/244 rule), which is stricter than a plain
 * item edit and is why this service checks the role itself before delegating.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WorkItemCancelService {

    /** Machine token of the 409 naming a held item; first in the message. */
    public static final String CANCEL_REQUIRES_RELEASE = "CANCEL_REQUIRES_RELEASE";

    public static final String DEPENDENTS_KEEP = "keep";
    public static final String DEPENDENTS_CANCEL = "cancel";
    public static final String DEPENDENTS_REDIRECT = "redirect";

    private final WorkItemRepository workItemRepository;
    private final WorkItemDependencyRepository dependencyRepository;
    private final WorkItemService workItemService;
    private final WorkItemDependencyService dependencyService;
    private final ProjectRepository projectRepository;
    private final ProjectActorService projectActorService;
    private final RequestActorResolver requestActorResolver;
    private final UserRepository userRepository;

    /**
     * WIKI4AI-141: the ADMIN branch of {@link #requireStackManage} — an agent token of
     * an ADMIN owner without the admin scope can no longer retire work items.
     */
    private final EffectiveAdmin effectiveAdmin;

    /**
     * WIKI4AI-237 §4: the warning a refused retirement leaves in the inbox of the agent
     * holding the item. Its own bean, and its own transaction, because the row has to
     * outlive the 409 that this method throws — see {@link WorkItemCancelNoticeService}.
     */
    private final WorkItemCancelNoticeService cancelNoticeService;

    /** One dependent item touched by the cancel, as the response lists it. */
    public record AffectedItemView(Long id, String title, String status) {
    }

    /** The cancel's full answer: the retired item plus what happened around it. */
    public record CancelResultView(WorkItemDTO item, String dependents,
                                   List<AffectedItemView> released,
                                   List<AffectedItemView> cancelled,
                                   List<AffectedItemView> redirected) {
    }

    @Transactional
    public CancelResultView cancel(Long id, WorkItemCancelRequestDTO request, String username) {
        if (request == null || request.getReason() == null || request.getReason().isBlank()) {
            throw new BadRequestException("Cancel requires a reason — send {\"reason\": \"…\"}. "
                    + "A retired item without a stated reason leaves the board unexplainable.");
        }
        String mode = request.getDependents() == null || request.getDependents().isBlank()
                ? DEPENDENTS_KEEP
                : request.getDependents().trim().toLowerCase(Locale.ROOT);
        if (!Set.of(DEPENDENTS_KEEP, DEPENDENTS_CANCEL, DEPENDENTS_REDIRECT).contains(mode)) {
            throw new BadRequestException("'dependents' must be one of keep|cancel|redirect, got: "
                    + request.getDependents());
        }

        // Visibility first (404 for a foreign private item, exactly like GET),
        // then the stricter stack-management role, before anything is read or written.
        WorkItemDTO visible = workItemService.getWorkItem(id, username);
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new AccessDeniedException("Authentication required to cancel a work item"));
        requireStackManage(visible.getProjectId(), user, username);

        WorkItem item = workItemRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Work item not found with id: " + id));
        if (WorkItem.STATUS_CLAIMED.equals(item.getStatus())
                || WorkItem.STATUS_RUNNING.equals(item.getStatus())) {
            // WIKI4AI-237 §4: "bežiacu položku nemožno umlčať". The refusal stands — an
            // item an agent is holding is not pulled out from under it by somebody
            // else's cancel — but it is not silent. The holder is warned in its own
            // transaction, which is the only way the warning can survive this throw.
            warnHolder(item, request.getReason(), username);
            throw new IllegalArgumentException(CANCEL_REQUIRES_RELEASE + ": work item " + id
                    + " is " + item.getStatus() + " — the agent working on it must release it"
                    + " (POST /api/v1/work-items/" + id + "/release with a reason) before it can"
                    + " be cancelled. Nothing was changed; the agent holding it was notified"
                    + " (event 'cancel_requested' in its inbox).");
        }
        if (WorkItem.STATUS_DONE.equals(item.getStatus())) {
            throw new BadRequestException("A 'done' item is not cancelled — it finished. "
                    + "Retirement is for items that will not be done.");
        }

        if (DEPENDENTS_REDIRECT.equals(mode)) {
            if (request.getRedirectTo() == null) {
                throw new BadRequestException("'redirectTo' is required when dependents='redirect'");
            }
            if (request.getRedirectTo().equals(id)) {
                throw new BadRequestException("A dependency cannot be redirected onto the item"
                        + " being cancelled");
            }
            if (workItemRepository.findById(request.getRedirectTo()).isEmpty()) {
                throw new EntityNotFoundException(
                        "Redirect target work item not found with id: " + request.getRedirectTo());
            }
        }

        List<AffectedItemView> released = new java.util.ArrayList<>();
        List<AffectedItemView> cancelled = new java.util.ArrayList<>();
        List<AffectedItemView> redirected = new java.util.ArrayList<>();

        for (WorkItemDependency edge : dependencyRepository.findByDependsOnItemId(id)) {
            WorkItem dependent = workItemRepository.findById(edge.getWorkItemId()).orElse(null);
            if (dependent == null) {
                dependencyRepository.delete(edge);
                continue;
            }
            switch (mode) {
                case DEPENDENTS_CANCEL -> {
                    if (WorkItem.STATUS_CLAIMED.equals(dependent.getStatus())
                            || WorkItem.STATUS_RUNNING.equals(dependent.getStatus())) {
                        warnHolder(dependent, request.getReason(), username);
                        throw new IllegalArgumentException(CANCEL_REQUIRES_RELEASE
                                + ": dependent work item " + dependent.getId() + " '"
                                + dependent.getTitle() + "' is " + dependent.getStatus()
                                + " — it must be released before it can be cancelled too."
                                + " Nothing was changed; the agent holding it was notified"
                                + " (event 'cancel_requested' in its inbox).");
                    }
                    if (!WorkItem.STATUS_DONE.equals(dependent.getStatus())
                            && !WorkItem.STATUS_CANCELLED.equals(dependent.getStatus())) {
                        retire(dependent.getId(), request.getReason(), username);
                        cancelled.add(new AffectedItemView(dependent.getId(),
                                dependent.getTitle(), WorkItem.STATUS_CANCELLED));
                    }
                }
                case DEPENDENTS_REDIRECT -> {
                    // add-then-delete: the 236 cycle guard runs while the old edge
                    // is still visible, so a redirect that would close a cycle is
                    // refused (409 DEPENDENCY_CYCLE) and the transaction rolls back
                    // with the item still uncancelled.
                    dependencyService.addDependency(dependent.getId(),
                            request.getRedirectTo(), username);
                    dependencyRepository.delete(edge);
                    redirected.add(new AffectedItemView(dependent.getId(),
                            dependent.getTitle(), dependent.getStatus()));
                }
                default -> {
                    dependencyRepository.delete(edge);
                    released.add(new AffectedItemView(dependent.getId(),
                            dependent.getTitle(), dependent.getStatus()));
                }
            }
        }

        WorkItemDTO retired = retire(id, request.getReason(), username);
        return new CancelResultView(retired, mode, released, cancelled, redirected);
    }

    /** The one retirement path: the item's own update, with the reason in the thread. */
    private WorkItemDTO retire(Long itemId, String reason, String username) {
        return workItemService.updateWorkItem(itemId, WorkItemRequestDTO.builder()
                .status(WorkItem.STATUS_CANCELLED)
                .reason(reason)
                .build(), username);
    }

    /**
     * Warn the agent that holds {@code item} that somebody tried to retire it.
     *
     * <p>Called immediately before the 409, never after it: the throw ends the request and
     * rolls its transaction back, and the warning is written in a transaction of its own
     * so that rollback is exactly what it is designed to survive. An item held by a row
     * with no assignee has nobody to warn, and an event addressed to nobody is unreadable
     * in every stream — that case is skipped rather than invented.
     */
    private void warnHolder(WorkItem item, String reason, String username) {
        Long holder = item.getAssigneeActorId();
        if (holder == null) {
            return;
        }
        cancelNoticeService.warnCancelRequested(item.getId(), holder, item.getStatus(),
                requestActorResolver.currentAttributionActorId(username), username, reason);
    }

    /** Owner, ADMIN user, or an actor with at least 'planner' — the card's §6. */
    private void requireStackManage(Long projectId, User user, String username) {
        Project project = projectRepository.findById(projectId).orElse(null);
        boolean isOwner = project != null && project.getOwner() != null
                && user.getId() != null && user.getId().equals(project.getOwner().getId());
        if (isOwner || effectiveAdmin.mayActAsAdmin(user)) {
            return;
        }
        Long actorId = requestActorResolver.currentAttributionActorId(username);
        if (projectActorService.hasAtLeast(projectId, actorId, ProjectActor.ROLE_PLANNER)) {
            return;
        }
        throw new AccessDeniedException("Only the project owner, an ADMIN user, or an actor with"
                + " at least the '" + ProjectActor.ROLE_PLANNER + "' role can cancel a work item"
                + " (WIKI4AI-237 §6: a worker may propose, not retire)");
    }
}
