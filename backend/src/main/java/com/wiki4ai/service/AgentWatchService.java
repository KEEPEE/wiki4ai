package com.wiki4ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
import com.wiki4ai.repository.WorkItemRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The stalled-agent and idle-queue watch of WIKI4AI-239: wiki4ai notices on its own
 * that a manager's session went quiet over work it holds, and that a project's ready
 * queue sits unheld — the two checks the director had to keep in an external
 * {@code director_watch.py} until now.
 *
 * <h2>The two rules, as the card states them</h2>
 * <ul>
 *   <li><b>{@code agent_stalled}</b> — an agent holds a work item in status
 *   {@code running} and shows no activity for more than X minutes. Activity is what
 *   presence already measures (WIKI4AI-133: {@code actors.last_seen_at}) plus the
 *   actor's newest row in {@code work_item_events} — an agent that claims, renews or
 *   comments is alive even between heartbeats.</li>
 *   <li><b>{@code queue_idle}</b> — the project has {@code ready} items and no agent
 *   holds anything ({@code claimed}/{@code running}) for more than Y minutes. The
 *   moment the project was last non-idle is derived from the audit trail: the newest
 *   {@code claimed} event, or the newest event that ended a hold
 *   ({@code claim_released} / {@code lease_expired} / {@code stale_claim_cleared},
 *   or a {@code status_changed} whose {@code from_status} was a held state). With no
 *   such event ever, the wait started with the oldest ready item.</li>
 * </ul>
 *
 * <h2>Once per episode — the acceptance core</h2>
 * A rule firing every minute is an inbox that trains nobody to ignore it. An episode
 * has a start and an end that are <b>derived, not stored</b>: the stalled episode ends
 * the moment the agent shows activity again; the idle episode ends the moment anything
 * is held again. The notification itself is the episode memory: a handoff comment
 * carrying {@code agent_stalled_for} / {@code queue_idle_for} (the dedup key of
 * WIKI4AI-244's {@code queue_empty_for}, same shape). A scan skips while an existing
 * notification is <b>newer than the last activity/hold-touch</b> — i.e. the condition
 * has not even had a chance to end since we notified. When the condition ends and
 * later re-starts, the previous notification is older than the activity that ended
 * the episode, and a fresh one is written. No state table, no column, nothing to
 * expire.
 *
 * <h2>Where the event goes: the inbox mechanism that already exists</h2>
 * Exactly the WIKI4AI-244 route: a {@code handoff} comment addressed to the project's
 * director actor ({@code to_handle}) lands in the director's inbox through the mention
 * stream of {@code ActorInboxService} — no new stream, no changed endpoint, the GET
 * still never moves a marker. On the board the episode is visible as a label on the
 * card itself: {@code watch:stalled} on the stalled running item,
 * {@code watch:queue-idle} on the anchor item of the idle project; the sweep removes
 * the label when the episode ends, so the board never shows a stall that is over.
 *
 * <h2>Authorship, stated plainly</h2>
 * The sweep has no credential, so its comments carry {@code author_actor_id = null} —
 * the same no-credential shape the lease reaper's events have, where the feed projects
 * the doer as {@code system/reaper}. The attribution rule of
 * {@code WorkItemCommentService.create} guards statements <i>callers</i> make; a sweep
 * is not a caller, and its payload names the rule that fired. The handoff target rule
 * of WIKI4AI-174 (active actor, member of the project) is still enforced here, because
 * a notification that can never be read is the silent stall this card exists to end.
 *
 * <h2>Thresholds — the no-migration decision</h2>
 * Instance defaults are Spring properties, {@code wiki4ai.watch.stall-minutes} (25)
 * and {@code wiki4ai.watch.queue-idle-minutes} (20) — the card's own numbers. A project
 * overrides them with the label tokens {@code watch:stall-minutes=N} /
 * {@code watch:queue-idle-minutes=N} on any of its work items (the most recently
 * updated item carrying a token wins), and opts out entirely with {@code watch:off}.
 * Labels are how this layer already stores per-project state without a migration —
 * WIKI4AI-244 put the whole queue there — and the schema line is frozen at V30 with
 * V31/V32 outside main and Flyway {@code outOfOrder=false}: a settings column would
 * make this card wait on a stack it does not belong to. A webhook out of the box is
 * deliberately NOT added: the per-actor {@code webhook_url} column (V15) exists for an
 * integrator to wire, and sending to it from the sweep would need deployment secrets
 * this card must not invent.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentWatchService {

    /** Dedup payload key of the stall notification, naming the stalled agent's handle. */
    public static final String AGENT_STALLED_FOR_FIELD = "agent_stalled_for";

    /** Dedup payload key of the idle-queue notification, naming the project's slug. */
    public static final String QUEUE_IDLE_FOR_FIELD = "queue_idle_for";

    /** Board label on the card whose agent stalled; removed when the episode ends. */
    public static final String WATCH_STALL_LABEL = "watch:stalled";

    /** Board label on the anchor card of an idle-queue project; removed when it ends. */
    public static final String WATCH_QUEUE_IDLE_LABEL = "watch:queue-idle";

    /** Per-project threshold override label: {@code watch:stall-minutes=N}. */
    public static final String STALL_MINUTES_LABEL_PREFIX = "watch:stall-minutes=";

    /** Per-project threshold override label: {@code watch:queue-idle-minutes=N}. */
    public static final String QUEUE_IDLE_MINUTES_LABEL_PREFIX = "watch:queue-idle-minutes=";

    /** Per-project opt-out label: the sweep skips the project entirely. */
    public static final String WATCH_OFF_LABEL = "watch:off";

    /** Events that end a hold without being a status transition. */
    private static final List<String> HOLD_END_EVENTS = List.of(
            WorkItemEvent.EVENT_CLAIM_RELEASED,
            WorkItemEvent.EVENT_LEASE_EXPIRED,
            WorkItemEvent.EVENT_STALE_CLAIM_CLEARED);

    /** Statuses that mean "an agent holds this item". */
    private static final List<String> HELD_STATUSES =
            List.of(WorkItem.STATUS_CLAIMED, WorkItem.STATUS_RUNNING);

    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE = new TypeReference<>() {
    };

    private final WorkItemRepository workItemRepository;
    private final WorkItemCommentRepository workItemCommentRepository;
    private final WorkItemEventRepository workItemEventRepository;
    private final ProjectRepository projectRepository;
    private final ProjectActorRepository projectActorRepository;
    private final ActorRepository actorRepository;
    private final ObjectMapper objectMapper;

    @Value("${wiki4ai.watch.stall-minutes:25}")
    private long stallMinutes;

    @Value("${wiki4ai.watch.queue-idle-minutes:20}")
    private long queueIdleMinutes;

    /**
     * One sweep over every project that currently has running or ready work.
     * Deterministic entry point — this is what a test calls, exactly like
     * {@code WorkItemLeaseReaper.releaseExpired()}.
     *
     * @return how many notifications the sweep wrote in total
     */
    @Transactional
    public int scanAll() {
        Set<Long> projectIds = new LinkedHashSet<>();
        workItemRepository.findByStatusOrderByCreatedAtDesc(WorkItem.STATUS_RUNNING)
                .forEach(item -> projectIds.add(item.getProjectId()));
        workItemRepository.findByStatusOrderByCreatedAtDesc(WorkItem.STATUS_READY)
                .forEach(item -> projectIds.add(item.getProjectId()));
        int notified = 0;
        for (Long projectId : projectIds) {
            notified += scanProject(projectId);
        }
        return notified;
    }

    /**
     * One project, one decision each for the two rules. A project whose watch is off,
     * or which has no director actor to address, is skipped — the same bound the
     * queue-empty notification of WIKI4AI-244 accepts: the notification is a courtesy,
     * the state is the answer.
     */
    private int scanProject(Long projectId) {
        Project project = projectRepository.findById(projectId).orElse(null);
        if (project == null) {
            return 0;
        }
        List<WorkItem> items = workItemRepository.findByProjectIdOrderByCreatedAtDesc(projectId);
        if (items.stream().anyMatch(item -> decodeLabels(item.getLabels()).contains(WATCH_OFF_LABEL))) {
            return 0;
        }
        long stallThreshold = resolveThreshold(items, STALL_MINUTES_LABEL_PREFIX, stallMinutes);
        long idleThreshold = resolveThreshold(items, QUEUE_IDLE_MINUTES_LABEL_PREFIX, queueIdleMinutes);
        List<Long> itemIds = items.stream().map(WorkItem::getId).toList();
        List<WorkItemComment> handoffs = itemIds.isEmpty()
                ? List.of()
                : workItemCommentRepository.findByWorkItemIdIn(itemIds).stream()
                        .filter(c -> WorkItemComment.KIND_HANDOFF.equals(c.getKind()))
                        .toList();
        Optional<Actor> director = directorActor(project);
        if (director.isEmpty()) {
            log.debug("agent-watch: project {} has no director actor to notify", projectId);
            return 0;
        }
        int notified = 0;
        notified += watchStalled(project, items, handoffs, director.get(), stallThreshold);
        notified += watchQueueIdle(project, items, handoffs, director.get(), idleThreshold);
        return notified;
    }

    // ── Rule 1: agent_stalled ─────────────────────────────────────────────────

    private int watchStalled(Project project, List<WorkItem> items, List<WorkItemComment> handoffs,
                             Actor director, long thresholdMinutes) {
        LocalDateTime now = LocalDateTime.now();
        int notified = 0;
        Set<Long> stillStalledItems = new LinkedHashSet<>();
        Map<Long, LocalDateTime> lastActivityByActor = new LinkedHashMap<>();

        for (WorkItem item : items) {
            if (!WorkItem.STATUS_RUNNING.equals(item.getStatus()) || item.getAssigneeActorId() == null) {
                continue;
            }
            Actor agent = actorRepository.findById(item.getAssigneeActorId()).orElse(null);
            if (agent == null || !Actor.STATUS_ACTIVE.equals(agent.getStatus())) {
                continue;
            }
            LocalDateTime lastActivity = lastActivityOf(agent, item, lastActivityByActor);
            if (lastActivity == null || lastActivity.isAfter(now.minusMinutes(thresholdMinutes))) {
                continue; // active — no episode
            }
            stillStalledItems.add(item.getId());
            LocalDateTime lastNotice = newestNoticeFor(handoffs, AGENT_STALLED_FOR_FIELD,
                    agent.getHandle());
            if (lastNotice != null && !lastNotice.isBefore(lastActivity)) {
                continue; // episode already notified: nothing has happened since
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put(WorkItemCommentContract.HANDOFF_TARGET_FIELD, director.getHandle());
            payload.put("context", "agent_watch: agent '" + agent.getHandle() + "' holds running item #"
                    + item.getId() + " in project '" + project.getName() + "' with no activity since "
                    + lastActivity + " (> " + thresholdMinutes + " min).");
            payload.put(AGENT_STALLED_FOR_FIELD, agent.getHandle());
            payload.put("stalled_since", lastActivity.toString());
            payload.put("threshold_minutes", thresholdMinutes);
            writeHandoff(item.getId(), director,
                    "Agent '" + agent.getHandle() + "' nedrží aktivitu > " + thresholdMinutes
                            + " min pri položke #" + item.getId() + " (running). Riaditeľ: over reláciu agenta.",
                    payload);
            notified++;
        }

        // Board labels: on while the episode is, gone when it is not.
        for (WorkItem item : items) {
            boolean labelled = decodeLabels(item.getLabels()).contains(WATCH_STALL_LABEL);
            if (labelled && !stillStalledItems.contains(item.getId())) {
                setLabels(item, removeLabel(item, WATCH_STALL_LABEL));
            } else if (!labelled && stillStalledItems.contains(item.getId())) {
                setLabels(item, addLabel(item, WATCH_STALL_LABEL));
            }
        }
        return notified;
    }

    /** Presence heartbeat or newest audit event by the actor, whichever is later. */
    private LocalDateTime lastActivityOf(Actor agent, WorkItem heldItem,
                                         Map<Long, LocalDateTime> cache) {
        LocalDateTime cached = cache.get(agent.getId());
        if (cached != null) {
            return cached;
        }
        LocalDateTime last = agent.getLastSeenAt();
        LocalDateTime newestEvent = workItemEventRepository.findFirstByActorIdOrderByIdDesc(agent.getId())
                .map(WorkItemEvent::getCreatedAt).orElse(null);
        if (newestEvent != null && (last == null || newestEvent.isAfter(last))) {
            last = newestEvent;
        }
        // An agent that never heartbeated and never wrote an event is measured against
        // the item's own last touch — the claim that put it in running. That fallback
        // is per-item, so it is deliberately not cached.
        if (last == null) {
            return heldItem.getUpdatedAt();
        }
        cache.put(agent.getId(), last);
        return last;
    }

    // ── Rule 2: queue_idle ────────────────────────────────────────────────────

    private int watchQueueIdle(Project project, List<WorkItem> items, List<WorkItemComment> handoffs,
                               Actor director, long thresholdMinutes) {
        LocalDateTime now = LocalDateTime.now();
        List<WorkItem> ready = items.stream()
                .filter(i -> WorkItem.STATUS_READY.equals(i.getStatus())).toList();
        boolean anyHeld = items.stream().anyMatch(i -> HELD_STATUSES.contains(i.getStatus()));
        boolean idle = false;

        if (!ready.isEmpty() && !anyHeld) {
            Collection<Long> itemIds = items.stream().map(WorkItem::getId).toList();
            LocalDateTime lastHoldTouch = lastHoldTouch(itemIds, ready);
            if (lastHoldTouch != null && lastHoldTouch.isBefore(now.minusMinutes(thresholdMinutes))) {
                idle = true;
                LocalDateTime lastNotice = newestNoticeFor(handoffs, QUEUE_IDLE_FOR_FIELD,
                        project.getSlug());
                if (lastNotice == null || lastNotice.isBefore(lastHoldTouch)) {
                    WorkItem anchor = workItemRepository
                            .findFirstByProjectIdOrderByUpdatedAtDescIdDesc(project.getId()).orElse(null);
                    if (anchor != null) {
                        Map<String, Object> payload = new LinkedHashMap<>();
                        payload.put(WorkItemCommentContract.HANDOFF_TARGET_FIELD, director.getHandle());
                        payload.put("context", "agent_watch: project '" + project.getName() + "' has "
                                + ready.size() + " ready item(s) and nothing held since " + lastHoldTouch
                                + " (> " + thresholdMinutes + " min).");
                        payload.put(QUEUE_IDLE_FOR_FIELD, project.getSlug());
                        payload.put("idle_since", lastHoldTouch.toString());
                        payload.put("threshold_minutes", thresholdMinutes);
                        writeHandoff(anchor.getId(), director,
                                "Projekt '" + project.getName() + "' má ready položky a nik nič nedrží > "
                                        + thresholdMinutes + " min. Riaditeľ: priraď položky fronty.",
                                payload);
                        setLabels(anchor, addLabel(anchor, WATCH_QUEUE_IDLE_LABEL));
                        return 1;
                    }
                }
            }
        }

        // Episode over (something is held again, or nothing is ready): clear the label.
        if (!idle) {
            for (WorkItem item : items) {
                if (decodeLabels(item.getLabels()).contains(WATCH_QUEUE_IDLE_LABEL)) {
                    setLabels(item, removeLabel(item, WATCH_QUEUE_IDLE_LABEL));
                }
            }
        }
        return 0;
    }

    /**
     * When the project was last non-idle: the newest hold-start or hold-end event, or
     * the oldest ready item's creation when the project never held anything at all.
     */
    private LocalDateTime lastHoldTouch(Collection<Long> itemIds, List<WorkItem> ready) {
        LocalDateTime last = null;
        Optional<WorkItemEvent> claimed = workItemEventRepository
                .findFirstByWorkItemIdInAndEventOrderByIdDesc(itemIds, WorkItemEvent.EVENT_CLAIMED);
        if (claimed.isPresent()) {
            last = claimed.get().getCreatedAt();
        }
        Optional<WorkItemEvent> ended = workItemEventRepository
                .findFirstByWorkItemIdInAndEventInOrderByIdDesc(itemIds, HOLD_END_EVENTS);
        if (ended.isPresent() && (last == null || ended.get().getCreatedAt().isAfter(last))) {
            last = ended.get().getCreatedAt();
        }
        Optional<WorkItemEvent> transition = workItemEventRepository
                .findFirstByWorkItemIdInAndEventAndFromStatusInOrderByIdDesc(
                        itemIds, WorkItemEvent.EVENT_STATUS_CHANGED, HELD_STATUSES);
        if (transition.isPresent() && (last == null || transition.get().getCreatedAt().isAfter(last))) {
            last = transition.get().getCreatedAt();
        }
        if (last == null) {
            last = ready.stream().map(WorkItem::getCreatedAt)
                    .filter(Objects::nonNull).min(LocalDateTime::compareTo).orElse(null);
        }
        return last;
    }

    // ── The episode memory: the notification itself ───────────────────────────

    /** Created_at of the newest handoff carrying {@code field = value}, or null. */
    private LocalDateTime newestNoticeFor(List<WorkItemComment> handoffs, String field, String value) {
        LocalDateTime newest = null;
        for (WorkItemComment comment : handoffs) {
            Map<String, Object> payload = decodePayload(comment.getPayload());
            if (payload == null || !value.equals(payload.get(field))) {
                continue;
            }
            if (comment.getCreatedAt() != null && (newest == null || comment.getCreatedAt().isAfter(newest))) {
                newest = comment.getCreatedAt();
            }
        }
        return newest;
    }

    /**
     * The system-authored handoff. The target is re-checked here (active actor, member
     * of the project — WIKI4AI-174) because this write bypasses
     * {@code WorkItemCommentService.create}, which refuses a caller without a
     * credential; the sweep has none, and its author column stays null exactly like a
     * row whose actor left the registry.
     */
    private void writeHandoff(Long workItemId, Actor director, String body, Map<String, Object> payload) {
        workItemCommentRepository.save(WorkItemComment.builder()
                .workItemId(workItemId)
                .authorActorId(null)
                .kind(WorkItemComment.KIND_HANDOFF)
                .body(body)
                .payload(toJson(payload))
                .build());
    }

    /**
     * The actor to address as director: an active actor holding the {@code admin} role
     * in the project, preferring the one owned by the project's owner — the same
     * selection WIKI4AI-244 notifies, so the two watch notifications reach one inbox.
     * <p>
     * Walked in {@code actor_id} order for the same reason as the queue-empty
     * selection: with several admin actors and none owned by the project's
     * owner, the addressed director has to be a function of the state, not of
     * the order the database returns the rows in.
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

    /** Per-project threshold: the token on the most recently updated item wins. */
    private long resolveThreshold(List<WorkItem> items, String prefix, long fallback) {
        long value = fallback;
        LocalDateTime seen = null;
        for (WorkItem item : items) {
            for (String label : decodeLabels(item.getLabels())) {
                if (!label.startsWith(prefix)) {
                    continue;
                }
                try {
                    long parsed = Long.parseLong(label.substring(prefix.length()).trim());
                    if (parsed > 0 && (seen == null || !item.getUpdatedAt().isBefore(seen))) {
                        seen = item.getUpdatedAt();
                        value = parsed;
                    }
                } catch (NumberFormatException ignored) {
                    // a hand-typed token is not a threshold
                }
            }
        }
        return value;
    }

    // ── Labels and payload (same encodings as WorkItemQueueService) ───────────

    private List<String> decodeLabels(String labels) {
        if (labels == null || labels.isBlank()) {
            return List.of();
        }
        return Arrays.stream(labels.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private String addLabel(WorkItem item, String label) {
        List<String> labels = new ArrayList<>(decodeLabels(item.getLabels()));
        labels.add(label);
        return String.join(",", labels);
    }

    private String removeLabel(WorkItem item, String label) {
        return decodeLabels(item.getLabels()).stream()
                .filter(l -> !l.equals(label))
                .reduce((a, b) -> a + "," + b)
                .orElse(null);
    }

    /**
     * The board marker is written as a targeted JPQL update of the {@code labels}
     * column only — not a load-and-save. A load-and-save would move
     * {@code updated_at} (the item's {@code @PreUpdate}) and collide with the row's
     * {@code @Version}: a marker write is not an edit of the item (same reasoning as
     * pinning a project, WIKI4AI-184), and a version clash inside the sweep's
     * transaction would poison the whole tick, not just one label. The race this
     * accepts — a concurrent label edit by the item's agent can overwrite the marker
     * or be overwritten by it — costs a marker until the next tick; the notification
     * itself never rides on it.
     */
    private void setLabels(WorkItem item, String labels) {
        workItemRepository.replaceLabels(item.getId(), labels);
        item.setLabels(labels);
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

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("watch payload cannot be serialised", e);
        }
    }
}
