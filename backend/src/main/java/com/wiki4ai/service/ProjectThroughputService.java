package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ProjectThroughputResponseDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ActorAvailability;
import com.wiki4ai.model.ActorOverride;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Reservation;
import com.wiki4ai.model.ResourceAvailability;
import com.wiki4ai.model.ResourceOverride;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemChange;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorAvailabilityRepository;
import com.wiki4ai.repository.ActorOverrideRepository;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.ReservationRepository;
import com.wiki4ai.repository.ResourceAvailabilityRepository;
import com.wiki4ai.repository.ResourceOverrideRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemChangeRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
import com.wiki4ai.service.ResourceScheduleCalculator.Evaluation;
import com.wiki4ai.service.ResourceScheduleCalculator.Interval;
import com.wiki4ai.service.ResourceScheduleCalculator.Transition;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The per-actor throughput of a project (WIKI4AI-247): closed items, merged MRs,
 * median work time and idle/offline seconds, grouped by actor, over a window.
 *
 * <h2>Why there is no migration (D-104 decision, stated for the record)</h2>
 * The card builds on 230 ({@code work_item_changes}, V30) and 222 (the project feed,
 * which reads {@code work_item_events} V21 and {@code work_item_comments} V22). Every
 * number here is a fold over rows those stories already append: a closed item is a
 * {@code status_changed} into {@code done}, a cycle is a first activity followed by
 * that transition on the same item, a merged MR is a {@code work_item_changes} row in
 * state {@code merged}, and a hold is a {@code claimed} until the event that ends it.
 * A stored counter would be a second source of truth that can drift from the trail it
 * summarizes, and the schema ladder is frozen at V30 with V31/V32 outside main and
 * Flyway {@code outOfOrder=false} — a V33 here would make this card wait on a stack it
 * does not belong to. So: derived, append-only inputs, no reservation, no migration.
 * WIKI4AI-262 kept that rule: every new number folds over rows that already exist —
 * comments, availability rows, overrides, reservations — nothing was added to the schema.
 *
 * <h2>The hold rule is WIKI4AI-239's rule, not a new one</h2>
 * "Active" is defined against the same held-state vocabulary the watch of 239 uses:
 * a hold opens at {@code claimed} and ends at {@code claim_released} /
 * {@code lease_expired} / {@code stale_claim_cleared} or a {@code status_changed}
 * whose {@code toStatus} leaves {@code claimed}/{@code running}. The thresholds of
 * 239 ({@code wiki4ai.watch.stall-minutes}) are deliberately NOT reused: this card
 * reports durations, not threshold alerts, and importing the threshold would create
 * a second meaning for a number this service does not own. Overlapping holds are
 * unioned, so an agent running three items is busy once, not three times — the
 * owner's question ("do three agents do more than one?") is about wall-clock work.
 *
 * <h2>WIKI4AI-262: three numbers were measuring the wrong thing</h2>
 * The incident report of 2026-11-23 (project 128) showed a median claim→done of
 * 1.4 seconds, an idle figure for an agent whose machine was switched off per its
 * schedule, and merged MRs on an actor who had not worked in the window. Each was a
 * faithful fold over the trail — and each answered a different question than the one
 * the director was asking. Three rules changed, all derived, all additive on the wire:
 * <ol>
 *   <li><b>Work time runs from the first activity, not from the claim.</b> An agent
 *       that claims only at the end still worked: the cycle starts at the earliest of
 *       the claim, a transition into {@code running}, a comment the actor wrote, or a
 *       change the actor registered — and it runs to the {@code done} transition.
 *       Samples shorter than {@value #RELIABLE_SAMPLE_MIN_SECONDS} seconds measure a
 *       transition, not work: they are counted in
 *       {@code claimToDoneUnreliableSamples} and excluded from the median, so a short
 *       sample can never bend the median without a flag saying so.</li>
 *   <li><b>Idle is only inside the effective availability window.</b> A machine off
 *       per its schedule is offline, not idle. The window used is the actor's own
 *       {@code actor_availability} + {@code actor_overrides} (WIKI4AI-251 MR2) when it
 *       exists; otherwise the windows of the resources the actor held reservations on
 *       during the window (the fallback the incident names: {@code demo-pc-207} is a
 *       resource, and an agent runs on a machine); otherwise the whole window, which
 *       is the pre-262 behaviour — no schedule has ever meant available around the
 *       clock, the same rule the claim gate of 251 MR2 states. The arithmetic is
 *       {@link ResourceScheduleCalculator}'s, effective window = recurring +
 *       overrides, exactly as the gate and the inbox warning compute it, so the
 *       offline figure and the {@code WINDOW_CLOSING} gate can never disagree.</li>
 *   <li><b>A merged MR counts when its merge was observed in the window, and the
 *       answer says under whom.</b> {@code work_item_changes} (V30) has no
 *       {@code mergedAt} and no actor column, and the mirror records no caller — the
 *       merge actor is not persisted anywhere, and this service does not invent one.
 *       The row's {@code updated_at} is the only timestamp the trail carries, so it is
 *       the merge-observation time: a change whose observation falls outside the
 *       window is not counted, and a change registered before the window but observed
 *       merged inside it is additionally flagged in {@code mergedMrsLateMirror} — the
 *       population where a retroactively mirrored MR could masquerade as this window's
 *       work. Attribution is returned twice: {@code mergedMrs} under the holder who
 *       last claimed (else closed) the item — the pre-262 rule, kept for consumers —
 *       and {@code mergedMrsAuthored} under the actor of the {@code review_requested}
 *       event that registered the change, the closest the trail comes to an author.
 *       Where the two diverge, the MR was held by one actor and registered by another.</li>
 * </ol>
 *
 * <h2>Attribution, stated plainly</h2>
 * Events name the actor who caused them; that is the only attribution the trail
 * supports. Closed items and cycles are attributed to the actor of the {@code done}
 * transition. Work-time activity is attributed per actor: only the done actor's own
 * comments and events start his clock, and automatic {@code status} comments are not
 * activity — they mirror the {@code status_changed} event that already is, and the
 * one written at {@code done} would otherwise start the clock at the moment it ends.
 * The same {@code actorId = null} unattributed shape {@link ActorMetricsService} and
 * the FE of WIKI4AI-164 already render carries work no event names an actor for.
 *
 * <h2>Access is the feed's rule (WIKI4AI-222)</h2>
 * Unknown project or foreign private project → 404 (existence not revealed); ADMIN,
 * the project's owner, or a verified actor holding at least {@code viewer} → 200;
 * anybody else → 403. Throughput is the observer's read the feed already is, so it
 * gets the observer's rule — one step looser than the timeline's {@code worker}, and
 * it names no secret: the audit payload never carries a claim token (V21).
 *
 * <h2>GET never advances anything</h2>
 * There is no marker, no cursor, no side effect. Two calls in an unchanged world
 * return the same numbers.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectThroughputService {

    /** Same floor as {@link ActorMetricsService}: a bound the TIMESTAMP column cannot represent is a 500. */
    static final LocalDateTime DEFAULT_FROM = LocalDateTime.of(1970, 1, 1, 0, 0, 0);

    /**
     * A work-time sample of at least this many seconds is reliable (WIKI4AI-262).
     * Below it, the sample measures the transition, not the work — the incident's
     * 1.4 s median was two samples of a claim made moments before {@code done}.
     * The bound is a floor, not a ceiling: a long sample can be noise too, but the
     * median is robust to that and no flag can honestly call a slow week broken.
     */
    public static final double RELIABLE_SAMPLE_MIN_SECONDS = 60.0;

    /** The held states, identical to {@code AgentWatchService.HELD_STATUSES} (WIKI4AI-239). */
    private static final List<String> HELD_STATUSES =
            List.of(WorkItem.STATUS_CLAIMED, WorkItem.STATUS_RUNNING);

    private final WorkItemEventRepository workItemEventRepository;
    private final WorkItemChangeRepository workItemChangeRepository;
    private final WorkItemCommentRepository workItemCommentRepository;
    private final ActorAvailabilityRepository actorAvailabilityRepository;
    private final ActorOverrideRepository actorOverrideRepository;
    private final ReservationRepository reservationRepository;
    private final ResourceAvailabilityRepository resourceAvailabilityRepository;
    private final ResourceOverrideRepository resourceOverrideRepository;
    private final WorkItemService workItemService;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ActorRepository actorRepository;
    private final ProjectActorService projectActorService;
    private final RequestActorResolver requestActorResolver;
    /**
     * WIKI4AI-141: private-project visibility and the ADMIN bypass of the throughput
     * gate run through {@link EffectiveAdmin#mayActAsAdmin}.
     */
    private final EffectiveAdmin effectiveAdmin;
    private final ObjectMapper objectMapper;

    /**
     * The throughput rows of one project over {@code [from, to]}.
     *
     * @param projectId the project measured
     * @param from      inclusive lower bound, null for "no lower bound"
     * @param to        inclusive upper bound, null for "now"
     * @param groupRaw  requested grouping; only {@code actor} exists today, anything
     *                  else is a 400 naming {@code group} rather than a silent answer
     *                  to a different question
     * @param username  the authenticated principal ("anonymous" resolves to nobody)
     * @throws EntityNotFoundException the project does not exist or is a private
     *                                 project of somebody else (404)
     * @throws AccessDeniedException   the caller may not observe this project (403)
     * @throws BadRequestException     {@code to} before {@code from}, or an unknown
     *                                 {@code group} (400)
     */
    @Transactional(readOnly = true)
    public ProjectThroughputResponseDTO throughput(Long projectId, LocalDateTime from,
                                                   LocalDateTime to, String groupRaw,
                                                   String username) {
        LocalDateTime windowFrom = (from == null) ? DEFAULT_FROM : from;
        LocalDateTime windowTo = (to == null) ? LocalDateTime.now() : to;
        if (windowTo.isBefore(windowFrom)) {
            throw new BadRequestException("Parameter 'to' must not be before parameter 'from'");
        }
        String group = normalizeGroup(groupRaw);
        requireThroughputAccess(projectId, username);

        // The window is clipped at "now": idle seconds measured into the future would
        // be invented time. (ActorMetricsService closes open periods the same way.)
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime effectiveTo = windowTo.isAfter(now) ? now : windowTo;

        List<Long> itemIds = workItemService.workItemIdsOfProject(projectId);

        // Full timelines, not just the window: a hold that opened before `from` and is
        // still open at `from` must count from the window start, and only the events
        // before the window can prove it. The window still decides which CLOSED items
        // and cycles are counted.
        List<WorkItemEvent> events = itemIds.isEmpty()
                ? List.of()
                : workItemEventRepository
                        .findByWorkItemIdInOrderByWorkItemIdAscCreatedAtAscIdAsc(itemIds);
        List<WorkItemComment> comments = itemIds.isEmpty()
                ? List.of()
                : workItemCommentRepository.findByWorkItemIdIn(itemIds);
        List<WorkItemChange> mergedChanges = itemIds.isEmpty()
                ? List.of()
                : workItemChangeRepository.findByWorkItemIdInAndState(
                        itemIds, WorkItemChange.STATE_MERGED);

        Map<Long, Accumulator> byActor = new LinkedHashMap<>();
        Accumulator unattributed = new Accumulator();
        Map<Long, Long> mergedMrsByItem = new LinkedHashMap<>();

        // WIKI4AI-262: the review_requested event that first named a change carries
        // the actor-side view of that change — the registrant, the closest the trail
        // comes to an author. (The event's actor is who owed the action at
        // registration; the mirror that later moved the row to 'merged' names no
        // caller at all, and this service does not invent one.)
        Map<Long, Long> registrantByChangeId = registrantsOfChanges(events);

        Map<Long, List<WorkItemComment>> commentsByItem = new LinkedHashMap<>();
        for (WorkItemComment comment : comments) {
            commentsByItem.computeIfAbsent(comment.getWorkItemId(), k -> new ArrayList<>())
                    .add(comment);
        }

        // The read returned events grouped by item and oldest first — walk one item at
        // a time, exactly as ActorMetricsService walks its window.
        List<WorkItemEvent> item = new ArrayList<>();
        Long currentItem = null;
        for (WorkItemEvent event : events) {
            if (currentItem != null && !currentItem.equals(event.getWorkItemId())) {
                accumulateItem(item, commentsByItem.get(currentItem), windowFrom, effectiveTo,
                        byActor, unattributed, mergedMrsByItem);
                item.clear();
            }
            currentItem = event.getWorkItemId();
            item.add(event);
        }
        if (!item.isEmpty()) {
            accumulateItem(item, commentsByItem.get(currentItem), windowFrom, effectiveTo,
                    byActor, unattributed, mergedMrsByItem);
        }
        // An item with comments but no events at all still has activity to count.
        for (Map.Entry<Long, List<WorkItemComment>> entry : commentsByItem.entrySet()) {
            if (commentsHaveNoEvents(entry.getKey(), events)) {
                accumulateItem(List.of(), entry.getValue(), windowFrom, effectiveTo,
                        byActor, unattributed, mergedMrsByItem);
            }
        }

        for (WorkItemChange change : mergedChanges) {
            // WIKI4AI-262: a merged MR counts when its merge was OBSERVED in the
            // window. V30 has no mergedAt; updated_at is the only timestamp the row
            // carries, and it is when the mirror last moved it — the honest proxy,
            // with its limit stated on the DTO and in the MR, not papered over.
            LocalDateTime observed = change.getUpdatedAt();
            if (observed == null || observed.isBefore(windowFrom) || observed.isAfter(effectiveTo)) {
                continue;
            }
            Long holder = mergedMrsByItem.get(change.getWorkItemId());
            Accumulator holderAcc = holder == null
                    ? unattributed
                    : byActor.computeIfAbsent(holder, k -> new Accumulator());
            holderAcc.mergedMrs++;
            if (change.getCreatedAt() != null && change.getCreatedAt().isBefore(windowFrom)) {
                // Registered before the window, observed merged inside it: the
                // retroactive-mirror candidate. A flag, not a verdict.
                holderAcc.mergedMrsLateMirror++;
            }
            Long author = registrantByChangeId.get(change.getId());
            Accumulator authorAcc = author == null
                    ? unattributed
                    : byActor.computeIfAbsent(author, k -> new Accumulator());
            authorAcc.mergedMrsAuthored++;
        }

        List<ProjectThroughputResponseDTO.Row> rows =
                buildRows(byActor, unattributed, windowFrom, effectiveTo);
        List<Double> allSamples = new ArrayList<>();
        byActor.values().forEach(acc -> allSamples.addAll(acc.cycleSamples));
        allSamples.addAll(unattributed.cycleSamples);
        ProjectThroughputResponseDTO.Totals totals = totals(rows, allSamples);

        log.debug("Project throughput [{} , {}]: projectId={} events={} mergedChanges={} rows={}",
                windowFrom, windowTo, projectId, events.size(), mergedChanges.size(), rows.size());

        return ProjectThroughputResponseDTO.builder()
                .projectId(projectId)
                .from(windowFrom)
                .to(windowTo)
                .group(group)
                .rows(rows)
                .totals(totals)
                .build();
    }

    // ── Grouping ──────────────────────────────────────────────────────────────

    private static String normalizeGroup(String groupRaw) {
        if (groupRaw == null || groupRaw.isBlank()) {
            return ProjectThroughputResponseDTO.GROUP_ACTOR;
        }
        String value = groupRaw.trim().toLowerCase(Locale.ROOT);
        if (!ProjectThroughputResponseDTO.GROUP_ACTOR.equals(value)) {
            throw new BadRequestException("Parameter 'group' must be '"
                    + ProjectThroughputResponseDTO.GROUP_ACTOR + "'; got '" + groupRaw + "'");
        }
        return value;
    }

    // ── Access (the feed's rule, WIKI4AI-222) ─────────────────────────────────

    private void requireThroughputAccess(Long projectId, String username) {
        if (projectId == null) {
            throw new EntityNotFoundException("Project not found with id: null");
        }
        User user = resolveUser(username);
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new EntityNotFoundException("Project not found with id: " + projectId));
        if (Project.VISIBILITY_PRIVATE.equals(project.getVisibility())) {
            boolean isOwner = project.getOwner() != null && user != null
                    && user.getId() != null && user.getId().equals(project.getOwner().getId());
            if (!isOwner && !effectiveAdmin.mayActAsAdmin(user)) {
                throw new EntityNotFoundException("Project not found with id: " + projectId);
            }
        }
        // WIKI4AI-141: the ADMIN bypass of the throughput gate is an authorization
        // decision — the role counts only on a credential that may carry it.
        if (effectiveAdmin.mayActAsAdmin(user)) {
            return;
        }
        if (project.getOwner() != null && user != null && user.getId() != null
                && user.getId().equals(project.getOwner().getId())) {
            return;
        }
        Long actorId = requestActorResolver.currentAttributionActorId(username);
        if (actorId != null && projectActorService.hasAtLeast(project.getId(), actorId,
                ProjectActor.ROLE_VIEWER)) {
            return;
        }
        throw new AccessDeniedException("Project throughput may be read only by the project's"
                + " owner, an ADMIN user, or an actor holding at least the '"
                + ProjectActor.ROLE_VIEWER + "' role in it");
    }

    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    // ── Derivation ────────────────────────────────────────────────────────────

    /**
     * changeId → actor of the {@code review_requested} event that first registered
     * that change (WIKI4AI-262). The payload is the audit's own JSON; a row whose
     * payload does not parse names no one and is left unattributed rather than
     * guessed at.
     */
    private Map<Long, Long> registrantsOfChanges(List<WorkItemEvent> events) {
        Map<Long, Long> byChangeId = new HashMap<>();
        for (WorkItemEvent event : events) {
            if (!WorkItemEvent.EVENT_REVIEW_REQUESTED.equals(event.getEvent())
                    || event.getActorId() == null || event.getPayload() == null) {
                continue;
            }
            Long changeId = extractChangeId(event.getPayload());
            if (changeId != null) {
                byChangeId.putIfAbsent(changeId, event.getActorId());
            }
        }
        return byChangeId;
    }

    private Long extractChangeId(String payload) {
        try {
            Map<?, ?> parsed = objectMapper.readValue(payload, Map.class);
            Object value = parsed.get("changeId");
            return value instanceof Number number ? number.longValue() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean commentsHaveNoEvents(Long itemId, List<WorkItemEvent> events) {
        for (WorkItemEvent event : events) {
            if (itemId.equals(event.getWorkItemId())) {
                return false;
            }
        }
        return true;
    }

    /** One point of one item's timeline: an event, or a comment folded in (WIKI4AI-262). */
    private record TimelineEntry(LocalDateTime at, int seq, WorkItemEvent event,
                                 WorkItemComment comment) {
    }

    /**
     * Fold one item's chronological timeline into the per-actor accumulators.
     *
     * <p>Four cursors run over the same merged list: the <b>open hold</b> (who holds
     * the item and since when), the <b>open cycle</b> (the claim that may still end in
     * a done), the <b>first activity per actor since the last done</b> — the WIKI4AI-262
     * start of work time — and the <b>last claim / last done actor</b> of all time,
     * which is what a merged MR row, an entity with no actor column, is attributed to
     * under the holder rule.</p>
     */
    private void accumulateItem(List<WorkItemEvent> timeline, List<WorkItemComment> comments,
                                LocalDateTime windowFrom, LocalDateTime effectiveTo,
                                Map<Long, Accumulator> byActor, Accumulator unattributed,
                                Map<Long, Long> mergedMrsByItem) {
        Long holdActor = null;
        LocalDateTime holdFrom = null;
        LocalDateTime lastClaimAt = null;
        Long lastClaimActor = null;
        Long lastDoneActor = null;
        Map<Long, LocalDateTime> firstActivityByActor = new HashMap<>();
        Long itemId = timeline.isEmpty() ? comments.get(0).getWorkItemId() : timeline.get(0).getWorkItemId();

        List<TimelineEntry> entries = new ArrayList<>(timeline.size() + (comments == null ? 0 : comments.size()));
        for (WorkItemEvent event : timeline) {
            if (event.getCreatedAt() != null) {
                entries.add(new TimelineEntry(event.getCreatedAt(), 0, event, null));
            }
        }
        if (comments != null) {
            for (WorkItemComment comment : comments) {
                if (comment.getCreatedAt() != null) {
                    entries.add(new TimelineEntry(comment.getCreatedAt(), 1, null, comment));
                }
            }
        }
        entries.sort(Comparator.comparing(TimelineEntry::at).thenComparingInt(TimelineEntry::seq));

        for (TimelineEntry entry : entries) {
            String name = entry.event() == null ? null : entry.event().getEvent();
            Long actorId = entry.event() == null ? entry.comment().getAuthorActorId()
                    : entry.event().getActorId();
            LocalDateTime at = entry.at();

            if (entry.comment() != null) {
                // WIKI4AI-262: a comment the actor wrote is activity — work on the
                // item. The automatic 'status' comment is excluded: it mirrors the
                // status_changed event that already counts, and the one written at
                // `done` would otherwise start the clock at the moment it ends.
                if (!WorkItemComment.KIND_STATUS.equals(entry.comment().getKind())
                        && actorId != null) {
                    firstActivityByActor.putIfAbsent(actorId, at);
                }
                continue;
            }

            if (WorkItemEvent.EVENT_CLAIMED.equals(name)) {
                // A claim over an open hold closes it first: the trail can show
                // claim → (reaped silently) → claim, and the old hold must not run on.
                if (holdActor != null) {
                    addInterval(byActor, unattributed, holdActor, holdFrom, at, windowFrom, effectiveTo);
                }
                holdActor = actorId;
                holdFrom = at;
                lastClaimAt = at;
                lastClaimActor = actorId;

            } else if (WorkItemEvent.EVENT_CLAIM_RELEASED.equals(name)
                    || WorkItemEvent.EVENT_LEASE_EXPIRED.equals(name)
                    || WorkItemEvent.EVENT_STALE_CLAIM_CLEARED.equals(name)) {
                if (holdActor != null) {
                    // The hold time belongs to whoever held it, even when the reaper
                    // (actorId = the actor who lost it) or an admin closed it.
                    addInterval(byActor, unattributed, holdActor, holdFrom, at, windowFrom, effectiveTo);
                    holdActor = null;
                }

            } else if (WorkItemEvent.EVENT_STATUS_CHANGED.equals(name)) {
                String to = entry.event().getToStatus();
                if (to != null && !HELD_STATUSES.contains(to) && holdActor != null) {
                    addInterval(byActor, unattributed, holdActor, holdFrom, at, windowFrom, effectiveTo);
                    holdActor = null;
                }
                if (WorkItem.STATUS_RUNNING.equals(to) && actorId != null) {
                    // WIKI4AI-262: the first transition into running is activity.
                    firstActivityByActor.putIfAbsent(actorId, at);
                }
                if (WorkItem.STATUS_DONE.equals(to)) {
                    lastDoneActor = actorId;
                    if (!at.isBefore(windowFrom) && !at.isAfter(effectiveTo)) {
                        Accumulator acc = actorId == null
                                ? unattributed
                                : byActor.computeIfAbsent(actorId, k -> new Accumulator());
                        acc.closedItems++;
                        // WIKI4AI-262: work time runs from the first activity of the
                        // cycle — the claim, or the actor's own earlier running
                        // transition, comment or change registration, whichever came
                        // first — not from the claim alone.
                        LocalDateTime workStart = lastClaimAt;
                        LocalDateTime activity = actorId == null
                                ? null : firstActivityByActor.get(actorId);
                        if (activity != null && (workStart == null || activity.isBefore(workStart))) {
                            workStart = activity;
                        }
                        if (workStart != null && !at.isBefore(workStart)) {
                            acc.cycleSamples.add(secondsBetween(workStart, at));
                            lastClaimAt = null;
                            firstActivityByActor.clear();
                        }
                    }
                }

            } else if (WorkItemEvent.EVENT_REVIEW_REQUESTED.equals(name)) {
                // WIKI4AI-262: registering a change is activity on the item.
                if (actorId != null) {
                    firstActivityByActor.putIfAbsent(actorId, at);
                }

            } else if (WorkItemEvent.EVENT_DELETED.equals(name)) {
                if (holdActor != null) {
                    addInterval(byActor, unattributed, holdActor, holdFrom, at, windowFrom, effectiveTo);
                    holdActor = null;
                }
            }
            // 'lease_extended', 'created', 'ci_finished', 'ready_to_merge' open and
            // close nothing: a lease renewal keeps the hold that is already open,
            // exactly as 239 reads it.
        }

        // The item may still be held at the end of the trail: the hold runs to the end
        // of the window, never into the future.
        if (holdActor != null) {
            addInterval(byActor, unattributed, holdActor, holdFrom, effectiveTo, windowFrom, effectiveTo);
        }

        if (lastClaimActor != null || lastDoneActor != null) {
            mergedMrsByItem.put(itemId, lastClaimActor != null ? lastClaimActor : lastDoneActor);
        }
    }

    /** Clip [openFrom, closeAt] to the window and record it on the actor, if it is positive. */
    private static void addInterval(Map<Long, Accumulator> byActor, Accumulator unattributed,
                                    Long actorId, LocalDateTime openFrom, LocalDateTime closeAt,
                                    LocalDateTime windowFrom, LocalDateTime effectiveTo) {
        if (actorId == null || openFrom == null || closeAt == null) {
            return;
        }
        LocalDateTime start = openFrom.isBefore(windowFrom) ? windowFrom : openFrom;
        LocalDateTime end = closeAt.isAfter(effectiveTo) ? effectiveTo : closeAt;
        if (end.isAfter(start)) {
            byActor.computeIfAbsent(actorId, k -> new Accumulator())
                    .holds.add(new LocalDateTime[]{start, end});
        }
    }

    // ── Availability (WIKI4AI-262: offline is not idle) ───────────────────────

    /**
     * The effective open spans of one actor inside {@code [windowFrom, effectiveTo]}:
     * the actor's own availability window when it exists, else the windows of the
     * resources the actor held reservations on during the window, else the whole
     * window. The same effective-window rule (recurring + overrides) the claim gate
     * and the inbox warning of WIKI4AI-251 use, through the same calculator, so the
     * two can never disagree about when a window is open.
     */
    private List<LocalDateTime[]> effectiveOpenSpans(Long actorId, LocalDateTime windowFrom,
                                                     LocalDateTime effectiveTo) {
        ActorAvailability availability = actorAvailabilityRepository.findByActorId(actorId)
                .orElse(null);
        if (availability != null) {
            List<Interval> overrides = new ArrayList<>();
            for (ActorOverride row : actorOverrideRepository
                    .findByActorIdAndToAtAfterOrderByFromAtAsc(actorId, windowFrom)) {
                overrides.add(new Interval(row.getFromAt().toInstant(ZoneOffset.UTC),
                        row.getToAt().toInstant(ZoneOffset.UTC), row.isOn(),
                        ResourceScheduleCalculator.SOURCE_OVERRIDE, row.getNote(), row.getId()));
            }
            return openSpans(availability.getDays(), availability.getFromTime(),
                    availability.getToTime(), ZoneId.of(availability.zoneId()),
                    overrides, windowFrom, effectiveTo);
        }

        // Fallback (the incident names it): the agent runs on a machine, and the
        // machine's schedule is the agent's schedule. Resources the actor reserved
        // during the window, union of their windows; an unscheduled resource is up
        // around the clock, which is the whole window.
        List<LocalDateTime[]> spans = new ArrayList<>();
        List<Long> seenResources = new ArrayList<>();
        boolean scheduledResourceSeen = false;
        for (Reservation reservation : reservationRepository.findByActorIdOrderByCreatedAtDesc(actorId)) {
            if (reservation.getResourceId() == null || seenResources.contains(reservation.getResourceId())) {
                continue;
            }
            if (reservation.getCreatedAt() == null || !reservation.getCreatedAt().isBefore(effectiveTo)) {
                continue;
            }
            LocalDateTime reservationEnd = reservation.getExpiresAt();
            if (reservation.getReleasedAt() != null
                    && (reservationEnd == null || reservation.getReleasedAt().isBefore(reservationEnd))) {
                reservationEnd = reservation.getReleasedAt();
            }
            if (reservationEnd != null && !reservationEnd.isAfter(windowFrom)) {
                continue; // over before the window even opened
            }
            seenResources.add(reservation.getResourceId());
            ResourceAvailability resourceWindow =
                    resourceAvailabilityRepository.findByResourceId(reservation.getResourceId())
                            .orElse(null);
            if (resourceWindow == null) {
                return wholeWindow(windowFrom, effectiveTo);
            }
            scheduledResourceSeen = true;
            List<Interval> overrides = new ArrayList<>();
            for (ResourceOverride row : resourceOverrideRepository
                    .findByResourceIdAndToAtAfterOrderByFromAtAsc(reservation.getResourceId(), windowFrom)) {
                overrides.add(new Interval(row.getFromAt().toInstant(ZoneOffset.UTC),
                        row.getToAt().toInstant(ZoneOffset.UTC), row.isOn(),
                        ResourceScheduleCalculator.SOURCE_OVERRIDE, row.getNote(), row.getId()));
            }
            spans.addAll(openSpans(resourceWindow.getDays(), resourceWindow.getFromTime(),
                    resourceWindow.getToTime(), ZoneId.of(resourceWindow.zoneId()),
                    overrides, windowFrom, effectiveTo));
        }
        // A scheduled machine whose window does not touch this query window yields no
        // open spans — and that is the answer (offline), not a missing schedule. Only
        // when no reservation named a scheduled resource at all does "no schedule"
        // mean the pre-262 rule: available around the clock.
        if (!scheduledResourceSeen) {
            return wholeWindow(windowFrom, effectiveTo);
        }
        return spans;
    }

    /** One span covering the whole window — "no schedule means available around the clock". */
    private static List<LocalDateTime[]> wholeWindow(LocalDateTime windowFrom,
                                                     LocalDateTime effectiveTo) {
        return java.util.Collections.singletonList(new LocalDateTime[]{windowFrom, effectiveTo});
    }

    /**
     * The open spans of one schedule inside the window: the state at the window start
     * plus every flip after it, walked with {@link ResourceScheduleCalculator}'s own
     * arithmetic — wall clock resolved through ZonedDateTime, overrides resolved by
     * recency — because a hand-rolled copy of that is exactly the bug this class
     * exists to avoid.
     */
    private static List<LocalDateTime[]> openSpans(String daysSpec, LocalTime from, LocalTime to,
                                                   ZoneId zone, List<Interval> overrides,
                                                   LocalDateTime windowFrom, LocalDateTime effectiveTo) {
        Instant start = windowFrom.toInstant(ZoneOffset.UTC);
        Instant end = effectiveTo.toInstant(ZoneOffset.UTC);
        Evaluation atStart = ResourceScheduleCalculator.evaluate(daysSpec, from, to, zone,
                overrides, windowFrom.atZone(ZoneOffset.UTC), 0);
        List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(daysSpec, from, to,
                zone, overrides, start, end, Integer.MAX_VALUE);

        List<LocalDateTime[]> spans = new ArrayList<>();
        boolean open = atStart.inWindow();
        LocalDateTime cursor = windowFrom;
        for (Transition flip : flips) {
            LocalDateTime at = ResourceScheduleCalculator.toUtcLocal(flip.at());
            if (!at.isAfter(windowFrom)) {
                continue; // the state at windowFrom already reflects this boundary
            }
            if (at.isAfter(effectiveTo)) {
                break;
            }
            if (open && at.isAfter(cursor)) {
                spans.add(new LocalDateTime[]{cursor, at});
            }
            cursor = at;
            open = ResourceScheduleCalculator.KIND_OPEN.equals(flip.kind());
        }
        if (open && effectiveTo.isAfter(cursor)) {
            spans.add(new LocalDateTime[]{cursor, effectiveTo});
        }
        return spans;
    }

    // ── Rows and totals ───────────────────────────────────────────────────────

    private List<ProjectThroughputResponseDTO.Row> buildRows(Map<Long, Accumulator> byActor,
                                                             Accumulator unattributed,
                                                             LocalDateTime windowFrom,
                                                             LocalDateTime effectiveTo) {
        Map<Long, String> handles = new LinkedHashMap<>();
        if (!byActor.isEmpty()) {
            actorRepository.findAllById(byActor.keySet()).forEach(
                    actor -> handles.put(actor.getId(), actor.getHandle()));
        }
        double windowSeconds = secondsBetween(windowFrom, effectiveTo);

        List<ProjectThroughputResponseDTO.Row> rows = new ArrayList<>();
        byActor.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> rows.add(toRow(entry.getKey(),
                        handles.get(entry.getKey()), entry.getValue(),
                        windowSeconds, windowFrom, effectiveTo)));
        if (unattributed.isMeaningful()) {
            rows.add(toRow(null, null, unattributed, windowSeconds, windowFrom, effectiveTo));
        }
        return rows;
    }

    private ProjectThroughputResponseDTO.Row toRow(Long actorId, String handle,
                                                   Accumulator acc, double windowSeconds,
                                                   LocalDateTime windowFrom,
                                                   LocalDateTime effectiveTo) {
        double active = unionSeconds(acc.holds);
        // WIKI4AI-262: the unattributed row has no schedule to be offline from —
        // work no actor caused cannot be scheduled. Its idle stays the pre-262 rule.
        List<LocalDateTime[]> spans = actorId == null
                ? wholeWindow(windowFrom, effectiveTo)
                : effectiveOpenSpans(actorId, windowFrom, effectiveTo);
        double available = unionSeconds(spans);
        double activeInsideAvailable = intersectSeconds(acc.holds, spans);

        List<Double> reliableSamples = new ArrayList<>();
        long unreliable = 0;
        for (Double sample : acc.cycleSamples) {
            if (sample >= RELIABLE_SAMPLE_MIN_SECONDS) {
                reliableSamples.add(sample);
            } else {
                unreliable++;
            }
        }

        return ProjectThroughputResponseDTO.Row.builder()
                .actorId(actorId)
                .actorHandle(handle)
                .closedItems(acc.closedItems)
                .mergedMrs(acc.mergedMrs)
                .mergedMrsAuthored(acc.mergedMrsAuthored)
                .mergedMrsLateMirror(acc.mergedMrsLateMirror)
                .claimToDoneSamples(acc.cycleSamples.size())
                .claimToDoneReliableSamples(reliableSamples.size())
                .claimToDoneUnreliableSamples(unreliable)
                .claimToDoneMedianSeconds(median(reliableSamples))
                .activeSeconds(active)
                .availableSeconds(available)
                .idleSeconds(Math.max(0.0, available - activeInsideAvailable))
                .offlineSeconds(Math.max(0.0, windowSeconds - available))
                .build();
    }

    /**
     * Sum the rows; the median is over ALL reliable samples of the window together,
     * collected from the accumulators — a median of per-row medians would not be a
     * median, so the samples never travel through the Row DTO for this number.
     */
    private static ProjectThroughputResponseDTO.Totals totals(
            List<ProjectThroughputResponseDTO.Row> rows, List<Double> allSamples) {
        ProjectThroughputResponseDTO.Totals totals = ProjectThroughputResponseDTO.Totals.builder().build();
        for (ProjectThroughputResponseDTO.Row row : rows) {
            totals.setActorCount(totals.getActorCount() + (row.getActorId() == null ? 0 : 1));
            totals.setClosedItems(totals.getClosedItems() + row.getClosedItems());
            totals.setMergedMrs(totals.getMergedMrs() + row.getMergedMrs());
            totals.setMergedMrsAuthored(totals.getMergedMrsAuthored() + row.getMergedMrsAuthored());
            totals.setMergedMrsLateMirror(totals.getMergedMrsLateMirror() + row.getMergedMrsLateMirror());
            totals.setIdleSeconds(totals.getIdleSeconds() + row.getIdleSeconds());
            totals.setOfflineSeconds(totals.getOfflineSeconds() + row.getOfflineSeconds());
        }
        List<Double> reliable = new ArrayList<>();
        for (Double sample : allSamples) {
            if (sample >= RELIABLE_SAMPLE_MIN_SECONDS) {
                reliable.add(sample);
            }
        }
        totals.setClaimToDoneSamples(allSamples.size());
        totals.setClaimToDoneReliableSamples(reliable.size());
        totals.setClaimToDoneUnreliableSamples(allSamples.size() - reliable.size());
        totals.setClaimToDoneMedianSeconds(median(reliable));
        return totals;
    }

    /** Union of overlapping [start, end] intervals, in seconds. */
    private static double unionSeconds(List<LocalDateTime[]> holds) {
        double total = 0.0;
        for (LocalDateTime[] interval : mergeIntervals(holds)) {
            total += secondsBetween(interval[0], interval[1]);
        }
        return total;
    }

    /** Sort and merge overlapping [start, end] intervals into disjoint ascending ones. */
    private static List<LocalDateTime[]> mergeIntervals(List<LocalDateTime[]> intervals) {
        if (intervals.isEmpty()) {
            return List.of();
        }
        List<LocalDateTime[]> sorted = new ArrayList<>(intervals);
        sorted.sort(Comparator.comparing(h -> h[0]));
        List<LocalDateTime[]> merged = new ArrayList<>();
        LocalDateTime curStart = sorted.get(0)[0];
        LocalDateTime curEnd = sorted.get(0)[1];
        for (int i = 1; i < sorted.size(); i++) {
            LocalDateTime[] h = sorted.get(i);
            if (!h[0].isAfter(curEnd)) {
                if (h[1].isAfter(curEnd)) {
                    curEnd = h[1];
                }
            } else {
                merged.add(new LocalDateTime[]{curStart, curEnd});
                curStart = h[0];
                curEnd = h[1];
            }
        }
        merged.add(new LocalDateTime[]{curStart, curEnd});
        return merged;
    }

    /** Seconds common to two sets of intervals (both merged first, so holds never double-count). */
    private static double intersectSeconds(List<LocalDateTime[]> a, List<LocalDateTime[]> b) {
        List<LocalDateTime[]> left = mergeIntervals(a);
        List<LocalDateTime[]> right = mergeIntervals(b);
        double total = 0.0;
        int i = 0;
        int j = 0;
        while (i < left.size() && j < right.size()) {
            LocalDateTime lo = left.get(i)[0].isAfter(right.get(j)[0]) ? left.get(i)[0] : right.get(j)[0];
            LocalDateTime hi = left.get(i)[1].isBefore(right.get(j)[1]) ? left.get(i)[1] : right.get(j)[1];
            if (hi.isAfter(lo)) {
                total += secondsBetween(lo, hi);
            }
            if (left.get(i)[1].isBefore(right.get(j)[1])) {
                i++;
            } else {
                j++;
            }
        }
        return total;
    }

    /** Median of the samples; null for none, mean of the two middle values for an even count. */
    private static Double median(List<Double> samples) {
        if (samples.isEmpty()) {
            return null;
        }
        List<Double> sorted = new ArrayList<>(samples);
        sorted.sort(Comparator.naturalOrder());
        int mid = sorted.size() / 2;
        if (sorted.size() % 2 == 1) {
            return sorted.get(mid);
        }
        return (sorted.get(mid - 1) + sorted.get(mid)) / 2.0;
    }

    private static double secondsBetween(LocalDateTime from, LocalDateTime to) {
        double seconds = Duration.between(from, to).toNanos() / 1_000_000_000.0;
        return seconds < 0 ? 0.0 : seconds;
    }

    /** Mutable running totals of one actor while the timelines are walked. */
    private static final class Accumulator {
        long closedItems;
        long mergedMrs;
        long mergedMrsAuthored;
        long mergedMrsLateMirror;
        final List<Double> cycleSamples = new ArrayList<>();
        final List<LocalDateTime[]> holds = new ArrayList<>();

        boolean isMeaningful() {
            return closedItems > 0 || mergedMrs > 0 || mergedMrsAuthored > 0
                    || !cycleSamples.isEmpty() || !holds.isEmpty();
        }
    }
}
