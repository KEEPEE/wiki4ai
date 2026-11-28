package com.wiki4ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.WorkItemCommentRequestDTO;
import com.wiki4ai.dto.WorkItemDTO;
import com.wiki4ai.dto.WorkItemNextDTO;
import com.wiki4ai.dto.WorkItemQueueDTO;
import com.wiki4ai.dto.WorkItemQueueEntryDTO;
import com.wiki4ai.dto.WindowClosingWarningDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.util.Times;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The work queue of an actor in a project (WIKI4AI-244): an ordered list of work
 * items the director wants this actor to work through, and the scan that answers
 * "čo ďalej" in one call.
 *
 * <h2>Why the queue lives in labels and not in a table — the decision of this card</h2>
 * A queue is {@code (project, actor) -> ordered item ids}, which a dedicated table
 * would state most directly. This card deliberately does not add one: the schema
 * line is frozen at V29 on main, V30/V31/V32 sit in open MR stacks, and Flyway runs
 * with {@code outOfOrder=false} — a V33 here could not merge before that whole stack
 * lands, and the card would wait on three other stories. The queue is instead one
 * label token per queued item, {@code queue:<actorId>:<position>}, in the TEXT
 * column V20 already gives every work item. The Jira card itself names labels as an
 * acceptable home ("fronta sa dá uložiť do existujúcej tabuľky alebo ako label/pole").
 * <p>
 * What that buys and what it costs, stated plainly:
 * <ul>
 *   <li>the queue is visible on the item wherever labels are shown — the director
 *       sees the queue on the board without a new screen;</li>
 *   <li>the whole queue is one read of the project's items — the same read
 *       {@code listWorkItems} already performs, no new query shape;</li>
 *   <li>the cost is that a label write is an item write: a queue edit touches one
 *       row per queued item under their normal optimistic locking, and anyone who
 *       can edit an item's labels can in principle move it in a queue. The
 *       queue-edit endpoint itself is planner+ only; the label exposure is the
 *       documented trade of choosing no migration.</li>
 * </ul>
 * The token is scoped by {@code actorId}, not handle: handles are display names
 * actors can be renamed around, ids are what the queue belongs to.
 *
 * <h2>Dependencies: the {@code after:<ref>} label</h2>
 * There is no dependency table in this schema and this card does not invent one.
 * A queued item that must wait for another carries a label {@code after:<ref>},
 * where {@code <ref>} is the other item's numeric id or its globally unique
 * {@code external_ref} (the same key the Jira cards use). The dependency is met
 * when that item is {@code done} or {@code cancelled}; a reference that resolves
 * to nothing is reported as unmet rather than ignored — a typo in a gate must not
 * silently open the gate. An item whose own status is not {@code ready} is skipped
 * for that reason; "blocked-by" in the card's sense is exactly this pair of rules.
 *
 * <h2>The empty queue and the director's inbox</h2>
 * When the scan finds nothing to hand out, the endpoint answers 204 and the
 * director is told through the inbox mechanism that already exists: a
 * {@code handoff} comment (the mention stream of {@code ActorInboxService}) on the
 * project's most recently updated item, addressed to the project's director actor,
 * carrying {@code queue_empty_for} = the agent's handle. No new read endpoint, no
 * new stream, no invented event type. The write is deduplicated — a second empty
 * scan over the same anchor does not notify twice — so the 204 GET stays
 * effectively idempotent even though it can write the notification once.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WorkItemQueueService {

    /** Queue label: {@code queue:<actorId>:<position>}, position 1-based. */
    public static final String QUEUE_LABEL_PREFIX = "queue:";

    /** Dependency label: {@code after:<itemId or externalRef>}. */
    public static final String AFTER_LABEL_PREFIX = "after:";

    /**
     * Payload key of the queue-empty handoff naming the agent whose queue ran dry.
     * It is what the dedup reads back, and what a reader of the mention stream
     * filters on.
     */
    public static final String QUEUE_EMPTY_FOR_FIELD = "queue_empty_for";

    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE = new TypeReference<>() {
    };

    private final WorkItemRepository workItemRepository;
    private final WorkItemCommentRepository workItemCommentRepository;
    private final WorkItemCommentService workItemCommentService;
    private final ProjectRepository projectRepository;
    private final ProjectActorRepository projectActorRepository;
    private final ProjectActorService projectActorService;
    private final ActorRepository actorRepository;
    private final UserRepository userRepository;
    private final RequestActorResolver requestActorResolver;
    /**
     * WIKI4AI-141: the ADMIN branches of the queue gates (edit, read-membership,
     * private-project visibility) run through {@link EffectiveAdmin#mayActAsAdmin}.
     */
    private final EffectiveAdmin effectiveAdmin;
    private final ObjectMapper objectMapper;

    /**
     * The native gate of WIKI4AI-236. The scan reports it next to the label
     * {@code after:} reasons so {@code me/next} never points at an item the claim
     * endpoint would refuse: the two conventions share one vocabulary (done or
     * cancelled satisfies) and one answer. An item with no native dependency
     * costs one empty read and is judged exactly as before.
     */
    private final WorkItemDependencyService workItemDependencyService;

    /**
     * WIKI4AI-251 MR2: the same reason the claim endpoint refuses a claim
     * (409 WINDOW_CLOSING), read here so {@code me/next} can say it before the attempt.
     * Not a second gate — the scan still returns the item; this is the warning half of
     * one computation, which is why it calls into the gate's own service instead of
     * repeating its arithmetic.
     */
    private final WindowClosingService windowClosingService;

    // ── Read: the whole queue ─────────────────────────────────────────────────

    /**
     * The queue of one actor in one project, ordered, each entry annotated with
     * whether the next-scan would hand it out and why not if it would not.
     *
     * @throws EntityNotFoundException the project or the actor does not exist, or
     *                                 the project is private to the caller (404)
     */
    public WorkItemQueueDTO getQueue(Long projectId, Long actorId, String username) {
        User user = resolveUser(username);
        requireVisibleProject(projectId, user);
        requireActor(actorId);
        return queueDTO(projectId, actorId);
    }

    // ── Write: replace the queue (POST, never PUT — WIKI4AI-148 guard) ───────

    /**
     * Replace the actor's queue with {@code itemIds} in the given order. An empty
     * list clears it. Planner-or-above in the project (or the owner, or an ADMIN
     * user) — the card's "riaditeľ/planner".
     *
     * <h2>The queue mutex (follow-up to WIKI4AI-244)</h2>
     * The queue's invariant — positions a dense 1..n permutation, one token per
     * item — spans many work-item rows, and {@code @Version} on WorkItem only
     * fights writers of the SAME row. Two concurrent edits whose touched rows
     * are disjoint both commit and hand the same position to two items; two
     * edits whose rows overlap die on an OptimisticLockException instead of
     * serialising. So every writer takes the mutex first: the project row,
     * locked {@code FOR UPDATE} through {@code ProjectRepository
     * .findProjectByIdForUpdate} — the same spelling as the document-order mutex
     * of WIKI4AI-197 and the per-user-order mutex of WIKI4AI-200. The project
     * row always exists (the endpoint 404s without it), the queue is scoped to
     * the project (every item must belong to it), and taking it before the items
     * are read is what makes "lock first, read second" hold — reading first and
     * locking second renumbers from a stale snapshot.
     *
     * @throws BadRequestException     duplicate ids, or an id that is not a work
     *                                 item of this project (400)
     * @throws AccessDeniedException   the caller may not edit queues here (403)
     * @throws EntityNotFoundException the project or the actor does not exist (404)
     */
    @Transactional
    public WorkItemQueueDTO setQueue(Long projectId, Long actorId, List<Long> itemIds, String username) {
        User user = requireUser(username);
        Project project = requireVisibleProject(projectId, user);
        Long callerActorId = requestActorResolver.currentAttributionActorId(username);
        requireQueueEdit(project, user, callerActorId);
        requireActor(actorId);
        if (itemIds == null) {
            throw new BadRequestException("'itemIds' is required; send [] to clear the queue");
        }
        if (itemIds.stream().anyMatch(Objects::isNull)) {
            throw new BadRequestException("'itemIds' must not contain null");
        }
        if (new HashSet<>(itemIds).size() != itemIds.size()) {
            throw new BadRequestException("'itemIds' contains duplicate work item ids");
        }

        // The mutex, taken before the list is read (WIKI4AI-197/200 pattern).
        projectRepository.findProjectByIdForUpdate(projectId);

        // One read of the project's items is the whole scope: a queue entry that
        // names another project's item is a 400 naming it, never a silent drop.
        Map<Long, WorkItem> projectItems = new LinkedHashMap<>();
        workItemRepository.findByProjectIdOrderByCreatedAtDesc(projectId)
                .forEach(item -> projectItems.put(item.getId(), item));
        for (Long id : itemIds) {
            if (!projectItems.containsKey(id)) {
                throw new BadRequestException("Work item " + id
                        + " is not a work item of project " + projectId);
            }
        }

        String prefix = QUEUE_LABEL_PREFIX + actorId + ":";
        List<WorkItem> changed = new ArrayList<>();

        // Strip this actor's queue tokens from every project item first, then lay
        // the new positions down. Stripping first is what makes a replacement
        // total: an item that leaves the queue loses its position, and positions
        // never collide because the new list is written from 1 in one pass.
        for (WorkItem item : projectItems.values()) {
            List<String> labels = decodeLabels(item.getLabels());
            List<String> kept = labels.stream().filter(l -> !l.startsWith(prefix)).toList();
            if (kept.size() != labels.size()) {
                item.setLabels(encodeLabels(kept));
                item.setUpdatedByActorId(callerActorId);
                changed.add(item);
            }
        }
        int position = 1;
        for (Long id : itemIds) {
            WorkItem item = projectItems.get(id);
            List<String> labels = new ArrayList<>(decodeLabels(item.getLabels()));
            labels.add(prefix + position++);
            item.setLabels(encodeLabels(labels));
            item.setUpdatedByActorId(callerActorId);
            if (!changed.contains(item)) {
                changed.add(item);
            }
        }
        workItemRepository.saveAll(changed);
        return queueDTO(projectId, actorId);
    }

    // ── The scan: "čo ďalej" in one call ──────────────────────────────────────

    /**
     * The first queue entry of the calling actor that is {@code ready} and has no
     * unmet {@code after:} dependency, together with everything the scan skipped.
     * Empty when the actor's queue has nothing to hand out — the caller answers
     * that with 204, and this method has already notified the director.
     *
     * <p>
     * The caller must carry an actor (403 without one, exactly like a claim) and
     * must be a member of the project. Claiming is NOT done here: the returned
     * item is claimed through the existing atomic
     * {@code POST /work-items/{id}/claim}, so this scan never races the claim
     * guard — it only points at what to claim.
     */
    @Transactional
    public Optional<WorkItemNextDTO> next(Long projectId, String username) {
        User user = resolveUser(username);
        Project project = requireVisibleProject(projectId, user);
        Long actorId = requestActorResolver.currentAttributionActorId(username);
        if (actorId == null) {
            throw new AccessDeniedException(
                    "Reading 'next' requires an actor identity; this credential names no actor");
        }
        requireProjectMember(project, user, actorId);

        List<QueueEntry> queue = queueOf(projectId, actorId);
        List<WorkItemQueueEntryDTO> skipped = new ArrayList<>();
        Map<String, Optional<WorkItem>> refCache = new HashMap<>();

        // WIKI4AI-251 MR2: the actor's own window is read ONCE for the whole scan, not
        // once per queued item. The scan is a read of a queue; paying a schedule lookup
        // per entry would make the cost of "čo ďalej" grow with the queue.
        Optional<WindowClosingService.Closing> actorClosing =
                windowClosingService.actorClosingSoon(actorId);

        for (QueueEntry entry : queue) {
            String reason = skipReason(entry.item(), refCache);
            if (reason != null) {
                skipped.add(entryDTO(entry, false, reason));
                continue;
            }
            // The item is returned even when its window is closing. This endpoint is the
            // call that decides to claim, so it is the right place to say "that claim
            // will be refused, and here is why" — but turning the answer into 204 would
            // report a full queue as an empty one and send the director a "fronta prázdna"
            // event about work items nobody is complaining about. The refusal stays where
            // it is: POST /work-items/{id}/claim answers 409 WINDOW_CLOSING.
            return Optional.of(WorkItemNextDTO.builder()
                    .projectId(projectId)
                    .actorId(actorId)
                    .position(entry.position())
                    .queueSize(queue.size())
                    .skipped(skipped)
                    .item(toItemDTO(entry.item()))
                    .windowClosing(windowClosingWarning(actorId, entry.item().getId(),
                            actorClosing))
                    .build());
        }

        notifyQueueEmpty(project, actorId, queue.isEmpty() ? "empty" : "nothing_claimable", username);
        return Optional.empty();
    }

    /**
     * The closing that binds this claim, as the gate would apply it: the actor's window
     * first (the gate checks the actor first, and a warning that named a different
     * subject than the refusal would be a warning the caller could not act on), then the
     * earliest resource the item is holding.
     *
     * <p>Null when nothing closes inside the threshold — the common case, and the reason
     * the field is optional rather than an empty object.
     */
    private WindowClosingWarningDTO windowClosingWarning(
            Long actorId, Long workItemId,
            Optional<WindowClosingService.Closing> actorClosing) {
        if (actorClosing.isPresent()) {
            WindowClosingService.Closing closing = actorClosing.get();
            String handle = actorRepository.findById(actorId)
                    .map(Actor::getHandle)
                    .orElse("actor " + actorId);
            return WindowClosingWarningDTO.builder()
                    .subject("actor")
                    .subjectId(actorId)
                    .name(handle)
                    .closesAtUtc(Times.utc(ResourceScheduleCalculator.toUtcLocal(closing.at())))
                    .minutesLeft(closing.minutesLeft())
                    .thresholdMinutes(windowClosingService.getWindowClosingMinutes())
                    .consequence("claim will be refused with 409 WINDOW_CLOSING; extend the "
                            + "window with POST /api/v1/actors/" + actorId + "/override")
                    .build();
        }
        return windowClosingService.resourceClosingSoonForWorkItem(workItemId)
                .map(binding -> {
                    WindowClosingService.Closing closing = binding.closing();
                    return WindowClosingWarningDTO.builder()
                            .subject("resource")
                            .subjectId(binding.resourceId())
                            .name(binding.resourceKey())
                            .closesAtUtc(Times.utc(
                                    ResourceScheduleCalculator.toUtcLocal(closing.at())))
                            .minutesLeft(closing.minutesLeft())
                            .thresholdMinutes(windowClosingService.getWindowClosingMinutes())
                            .reservationId(binding.reservationId())
                            .consequence("claim will be refused with 409 WINDOW_CLOSING; "
                                    + "extend POST /api/v1/resources/" + binding.resourceKey()
                                    + "/override or release the reservation")
                            .build();
                })
                .orElse(null);
    }

    // ── Scan internals ────────────────────────────────────────────────────────

    /** One queued item at its position. */
    private record QueueEntry(WorkItem item, int position) {
    }

    /**
     * The queue read out of the labels: every item of the project carrying a
     * {@code queue:<actorId>:<n>} token, ordered by n. A token whose position is
     * not an integer is ignored — a hand-typed label is not a queue entry, and
     * refusing the whole read over one bad token would let a typo freeze a board.
     */
    private List<QueueEntry> queueOf(Long projectId, Long actorId) {
        String prefix = QUEUE_LABEL_PREFIX + actorId + ":";
        List<QueueEntry> entries = new ArrayList<>();
        for (WorkItem item : workItemRepository.findByProjectIdOrderByCreatedAtDesc(projectId)) {
            for (String label : decodeLabels(item.getLabels())) {
                if (!label.startsWith(prefix)) {
                    continue;
                }
                try {
                    entries.add(new QueueEntry(item, Integer.parseInt(label.substring(prefix.length()))));
                } catch (NumberFormatException ignored) {
                    // not a position — not a queue entry
                }
            }
        }
        entries.sort(Comparator.comparingInt(QueueEntry::position)
                .thenComparing(e -> e.item().getId()));
        return entries;
    }

    /** Why the scan would pass this item over, or null when it is claimable now. */
    private String skipReason(WorkItem item, Map<String, Optional<WorkItem>> refCache) {
        if (!WorkItem.STATUS_READY.equals(item.getStatus())) {
            return "status=" + item.getStatus();
        }
        for (String label : decodeLabels(item.getLabels())) {
            if (!label.startsWith(AFTER_LABEL_PREFIX)) {
                continue;
            }
            String ref = label.substring(AFTER_LABEL_PREFIX.length()).trim();
            if (ref.isEmpty()) {
                continue;
            }
            WorkItem dependency = refCache.computeIfAbsent(ref, r -> resolveRef(r)).orElse(null);
            if (dependency == null) {
                return AFTER_LABEL_PREFIX + ref + " unresolved";
            }
            if (!WorkItem.STATUS_DONE.equals(dependency.getStatus())
                    && !WorkItem.STATUS_CANCELLED.equals(dependency.getStatus())) {
                return AFTER_LABEL_PREFIX + ref + " is " + dependency.getStatus();
            }
        }
        // WIKI4AI-236: the native gate joins the label reasons. Same shape of
        // answer — a reason string — so the DTO of 244 is unchanged.
        List<String> nativeBlockers = workItemDependencyService.unmetBlockers(item.getId());
        if (!nativeBlockers.isEmpty()) {
            return "dependsOn: " + String.join("; ", nativeBlockers);
        }
        return null;
    }

    /** A numeric ref is an item id; anything else is the unique external_ref. */
    private Optional<WorkItem> resolveRef(String ref) {
        try {
            return workItemRepository.findById(Long.parseLong(ref));
        } catch (NumberFormatException notAnId) {
            return workItemRepository.findByExternalRef(ref);
        }
    }

    // ── The director's notification (existing inbox mechanism, no new stream) ──

    /**
     * Tell the project's director that this agent's queue ran dry, as a
     * {@code handoff} comment on the project's most recently updated item — the
     * mention stream of {@code ActorInboxService} then surfaces it in the
     * director's inbox with no new read endpoint.
     * <p>
     * Bounded by construction: no anchor item (an empty project), no director
     * actor (nobody with the {@code admin} actor role in the project), or an
     * existing un-addressed-around handoff naming this agent on the anchor — in
     * each case the notification is skipped and the 204 still stands. A
     * notification that cannot be written must never turn an empty queue into a
     * 500: the queue being empty is the answer, the notification is a courtesy.
     */
    private void notifyQueueEmpty(Project project, Long agentActorId, String reason, String username) {
        try {
            Actor agent = actorRepository.findById(agentActorId).orElse(null);
            if (agent == null) {
                return;
            }
            Optional<Actor> director = directorActor(project);
            if (director.isEmpty()) {
                log.debug("queue-empty: project {} has no director actor to notify", project.getId());
                return;
            }
            WorkItem anchor = workItemRepository
                    .findFirstByProjectIdOrderByUpdatedAtDescIdDesc(project.getId())
                    .orElse(null);
            if (anchor == null) {
                return;
            }
            for (WorkItemComment comment : workItemCommentRepository
                    .findByWorkItemIdIn(List.of(anchor.getId()))) {
                if (!WorkItemComment.KIND_HANDOFF.equals(comment.getKind())) {
                    continue;
                }
                Map<String, Object> payload = decodePayload(comment.getPayload());
                if (payload != null && agent.getHandle().equals(payload.get(QUEUE_EMPTY_FOR_FIELD))) {
                    return; // already notified on this anchor
                }
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put(WorkItemCommentContract.HANDOFF_TARGET_FIELD, director.get().getHandle());
            payload.put("context", "workitem_next: the queue of agent '" + agent.getHandle()
                    + "' in project '" + project.getName() + "' is " + reason
                    + ". Assign items with POST /projects/" + project.getId()
                    + "/actors/" + agentActorId + "/queue.");
            payload.put(QUEUE_EMPTY_FOR_FIELD, agent.getHandle());
            payload.put("reason", reason);
            workItemCommentService.create(anchor.getId(), WorkItemCommentRequestDTO.builder()
                    .kind(WorkItemComment.KIND_HANDOFF)
                    .body("Fronta agenta '" + agent.getHandle() + "' je prázdna (" + reason
                            + "). Riaditeľ: priraďte ďalšie položky fronty.")
                    .payload(payload)
                    .build(), username);
        } catch (RuntimeException e) {
            // The empty queue is the answer; the notification is best effort.
            log.warn("queue-empty notification skipped for project {}: {}",
                    project.getId(), e.getMessage());
        }
    }

    /**
     * The actor to notify as director: an active actor holding the {@code admin}
     * role in the project, preferring the one owned by the project's owner. The
     * handoff rules of WIKI4AI-174 require the target to be an active member
     * actor, so a director without an actor in the project cannot be notified
     * through the inbox — that is stated, not hidden.
     * <p>
     * The admin assignments are walked in {@code actor_id} order (audit of
     * WIKI4AI-244, WI 6 comment 1137): when no admin actor is owned by the
     * project's owner, the fallback recipient must not depend on the row order
     * the database happens to return — the same state must name the same
     * director every time.
     */
    private Optional<Actor> directorActor(Project project) {
        Actor fallback = null;
        for (ProjectActor assignment : projectActorRepository
                .findByProjectIdAndRoleOrderByActorIdAsc(project.getId(), ProjectActor.ROLE_ADMIN)) {
            Actor actor = actorRepository.findById(assignment.getActorId()).orElse(null);
            if (actor == null || !Actor.STATUS_ACTIVE.equals(actor.getStatus())) {
                continue;
            }
            if (project.getOwner() != null && actor.getOwnerUserId() != null
                    && actor.getOwnerUserId().equals(project.getOwner().getId())) {
                return Optional.of(actor);
            }
            if (fallback == null) {
                fallback = actor;
            }
        }
        return Optional.ofNullable(fallback);
    }

    // ── Access (SPEC rule 7: the rule lives here, once) ───────────────────────

    /** Owner, ADMIN user, or an actor holding at least 'planner' — the card's rule. */
    private void requireQueueEdit(Project project, User user, Long callerActorId) {
        if (user != null) {
            boolean isOwner = project.getOwner() != null
                    && user.getId() != null && user.getId().equals(project.getOwner().getId());
            if (isOwner || effectiveAdmin.mayActAsAdmin(user)) {
                return;
            }
        }
        if (projectActorService.hasAtLeast(project.getId(), callerActorId, ProjectActor.ROLE_PLANNER)) {
            return;
        }
        throw new AccessDeniedException("Only the project owner, an ADMIN user, or an actor with"
                + " at least the '" + ProjectActor.ROLE_PLANNER + "' role can edit an actor's queue");
    }

    /** Reading 'next' needs a stake in the project: any actor role, or owner/ADMIN. */
    private void requireProjectMember(Project project, User user, Long actorId) {
        if (user != null) {
            boolean isOwner = project.getOwner() != null
                    && user.getId() != null && user.getId().equals(project.getOwner().getId());
            if (isOwner || effectiveAdmin.mayActAsAdmin(user)) {
                return;
            }
        }
        if (projectActorService.getRole(project.getId(), actorId) != null) {
            return;
        }
        throw new AccessDeniedException("You can only read the queue of a project you are a"
                + " member of (any actor role), own, or administer");
    }

    private User requireUser(String username) {
        User user = resolveUser(username);
        if (user == null) {
            throw new AccessDeniedException("Authentication required");
        }
        return user;
    }

    private Project requireVisibleProject(Long projectId, User user) {
        if (projectId == null) {
            throw new EntityNotFoundException("Project not found with id: null");
        }
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new EntityNotFoundException("Project not found with id: " + projectId));
        if (Project.VISIBILITY_PRIVATE.equals(project.getVisibility())) {
            boolean isOwner = project.getOwner() != null && user != null
                    && user.getId() != null && user.getId().equals(project.getOwner().getId());
            if (!isOwner && !effectiveAdmin.mayActAsAdmin(user)) {
                throw new EntityNotFoundException("Project not found with id: " + projectId);
            }
        }
        return project;
    }

    private void requireActor(Long actorId) {
        if (actorId == null || actorRepository.findById(actorId).isEmpty()) {
            throw new EntityNotFoundException("Actor not found with id: " + actorId);
        }
    }

    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    // ── Conversion and label encoding (same TEXT encoding as WorkItemService) ──

    private WorkItemQueueDTO queueDTO(Long projectId, Long actorId) {
        List<QueueEntry> entries = queueOf(projectId, actorId);
        Map<String, Optional<WorkItem>> refCache = new HashMap<>();
        List<WorkItemQueueEntryDTO> dtos = new ArrayList<>();
        for (QueueEntry entry : entries) {
            String reason = skipReason(entry.item(), refCache);
            dtos.add(entryDTO(entry, reason == null, reason));
        }
        return WorkItemQueueDTO.builder().projectId(projectId).actorId(actorId).entries(dtos).build();
    }

    private WorkItemQueueEntryDTO entryDTO(QueueEntry entry, boolean claimable, String reason) {
        return WorkItemQueueEntryDTO.builder()
                .position(entry.position())
                .itemId(entry.item().getId())
                .title(entry.item().getTitle())
                .status(entry.item().getStatus())
                .claimable(claimable)
                .reason(reason)
                .build();
    }

    /**
     * The read shape of the next item. Built here rather than routed through
     * {@code WorkItemService.getWorkItem} to keep this service free of a circular
     * dependency; the fields mirror {@code WorkItemService.convertToDTO} minus the
     * claim token, which no read path carries (WIKI4AI-177).
     */
    private WorkItemDTO toItemDTO(WorkItem item) {
        return WorkItemDTO.builder()
                .id(item.getId())
                .projectId(item.getProjectId())
                .title(item.getTitle())
                .body(item.getBody())
                .status(item.getStatus())
                .priority(item.getPriority())
                .labels(decodeLabels(item.getLabels()))
                .parentId(item.getParentId())
                .externalRef(item.getExternalRef())
                .assigneeActorId(item.getAssigneeActorId())
                .leaseExpiresAt(item.getLeaseExpiresAt())
                .createdByUserId(item.getCreatedByUserId())
                .createdByActorId(item.getCreatedByActorId())
                .updatedByActorId(item.getUpdatedByActorId())
                .createdAt(item.getCreatedAt())
                .updatedAt(item.getUpdatedAt())
                .version(item.getVersion())
                .build();
    }

    private String encodeLabels(List<String> labels) {
        List<String> cleaned = labels.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        return cleaned.isEmpty() ? null : String.join(",", cleaned);
    }

    private List<String> decodeLabels(String labels) {
        if (labels == null || labels.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(labels.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private Map<String, Object> decodePayload(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(payload, PAYLOAD_TYPE);
        } catch (Exception e) {
            return null;
        }
    }
}
