package com.wiki4ai.service;

import com.wiki4ai.dto.WorkItemDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemDependency;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.CampaignItemRepository;
import com.wiki4ai.repository.CampaignRepository;
import com.wiki4ai.repository.WorkItemDependencyRepository;
import com.wiki4ai.repository.WorkItemRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
import java.util.Set;

/**
 * The human-facing stack (WIKI4AI-237 §1 and §5): one read that answers "what
 * is planned, in the order agents will take it", and one guarded write that
 * moves items inside it.
 *
 * <h2>Why a read endpoint and not the UI composing the rules itself</h2>
 * The card's acceptance line is "Prehľad zodpovedá tomu, čo vráti queue/next".
 * If the ordering rules lived in the UI as a second copy, the two would drift
 * the first time a rule changed. So the comparator lives here, once, mirroring
 * the documented rules of the MCP {@code queue_next}: a {@code kind:bug} item of
 * an active campaign first, then priority (urgent &gt; high &gt; medium &gt;
 * low), then the queue position the 244 scan already carries, then id. The
 * blockers each row reports are the same strings the 236 gate produces, so the
 * grey row in the UI and the 409 at claim time can never disagree.
 *
 * <h2>Why reorder writes through the 244 queue labels</h2>
 * The card says the order is stored as the rank {@code queue/next} uses after
 * priority, and the standing rule for this repo is that moving in the queue
 * goes through the existing 244 labels and endpoints. The 244 label
 * {@code queue:<actorId>:<position>} <em>is</em> that rank. A reorder therefore
 * re-lays the queue tokens of every actor queue in the project through
 * {@link WorkItemQueueService#setQueue} — no new column, no new ordering field
 * in any response body, and the optimistic locking of the item rows still
 * guards every move.
 *
 * <h2>The dependency guard on a move</h2>
 * An item must never end up below something it waits for (native dependsOn of
 * 236, or an {@code after:} label of 244, when the target is part of the same
 * reorder). The refusal is the gate's own 409 token {@code DEPENDENCY_BLOCKED}
 * with every violated pair named, so the UI can show the blockers as a list
 * instead of a generic error. The guard is the authority; the UI may dim the
 * buttons, but a move that slips through the UI is still refused here.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class QueueStackService {

    /** Label marking a stack item as a bug — the same convention queue_next reads. */
    public static final String KIND_BUG_LABEL = "kind:bug";

    private static final Map<String, Integer> PRIORITY_RANK =
            Map.of("urgent", 0, "high", 1, "medium", 2, "low", 3);

    private final WorkItemService workItemService;
    private final WorkItemQueueService workItemQueueService;
    private final WorkItemDependencyService workItemDependencyService;
    private final WorkItemRepository workItemRepository;
    private final WorkItemDependencyRepository dependencyRepository;
    private final CampaignRepository campaignRepository;
    private final CampaignItemRepository campaignItemRepository;
    private final ActorRepository actorRepository;

    /** One row of the stack, in pickup order. */
    public record StackEntryDTO(Long itemId, String title, Long projectId,
                                List<String> campaigns, String priority, String status,
                                boolean bug, String assigneeHandle,
                                List<String> waitingOn, List<String> waitedBy,
                                boolean blocked, List<Long> queuedForActorIds) {
    }

    /** The whole stack plus the note stating which rules produced the order. */
    public record StackViewDTO(List<StackEntryDTO> items, String note) {
    }

    /** Result of a reorder: what moved where, per affected actor queue. */
    public record ReorderResultDTO(Long projectId, List<Long> itemIds,
                                   List<Long> queuesRewritten) {
    }

    // ── Read: the stack in pickup order ───────────────────────────────────────

    public StackViewDTO stack(String campaign, Long projectId, String kind,
                              Boolean blockedOnly, String username) {
        List<WorkItemDTO> items = workItemService.listWorkItems(projectId, null, username);

        // Campaign names per item, computed once for the whole page.
        Map<Long, List<String>> campaignNames = new HashMap<>();
        Map<Long, List<Long>> campaignIds = new HashMap<>();
        Map<Long, Boolean> campaignDone = new HashMap<>();
        items.forEach(item -> campaignItemRepository.findByWorkItemId(item.getId())
                .forEach(membership -> campaignRepository.findById(membership.getCampaignId())
                        .ifPresent(c -> {
                            campaignNames.computeIfAbsent(item.getId(), k -> new ArrayList<>())
                                    .add(c.getName());
                            campaignIds.computeIfAbsent(item.getId(), k -> new ArrayList<>())
                                    .add(c.getId());
                            campaignDone.put(c.getId(), isCampaignDone(c.getId()));
                        })));

        List<StackEntryDTO> rows = new ArrayList<>();
        Map<Long, Boolean> bugActive = new HashMap<>();
        Map<Long, Integer> minPosition = new HashMap<>();
        for (WorkItemDTO item : items) {
            if (WorkItem.STATUS_DONE.equals(item.getStatus())
                    || WorkItem.STATUS_CANCELLED.equals(item.getStatus())) {
                continue; // the stack shows what can still be taken; history stays on the board
            }
            List<String> names = campaignNames.getOrDefault(item.getId(), List.of());
            boolean bug = item.getLabels() != null && item.getLabels().contains(KIND_BUG_LABEL);
            List<String> waitingOn = workItemDependencyService.unmetBlockers(item.getId());
            List<String> waitedBy = new ArrayList<>();
            for (WorkItemDependency edge : dependencyRepository.findByDependsOnItemId(item.getId())) {
                workItemRepository.findById(edge.getWorkItemId()).ifPresent(dependent -> {
                    if (!WorkItem.STATUS_DONE.equals(dependent.getStatus())
                            && !WorkItem.STATUS_CANCELLED.equals(dependent.getStatus())) {
                        waitedBy.add(dependent.getId() + " '" + dependent.getTitle() + "'");
                    }
                });
            }
            List<Long> queuedFor = new ArrayList<>();
            int minPos = Integer.MAX_VALUE;
            for (String label : item.getLabels() == null ? List.<String>of() : item.getLabels()) {
                if (label.startsWith(WorkItemQueueService.QUEUE_LABEL_PREFIX)) {
                    String[] parts = label.split(":");
                    if (parts.length == 3) {
                        try {
                            queuedFor.add(Long.parseLong(parts[1]));
                            minPos = Math.min(minPos, Integer.parseInt(parts[2]));
                        } catch (NumberFormatException ignored) {
                            // A malformed token is not ours to repair here; the 244
                            // scan ignores it the same way.
                        }
                    }
                }
            }
            if (campaign != null && !campaign.isBlank() && !names.contains(campaign)) {
                continue;
            }
            if ("bug".equalsIgnoreCase(kind) && !bug) {
                continue;
            }
            if (Boolean.TRUE.equals(blockedOnly) && waitingOn.isEmpty()) {
                continue;
            }
            String assigneeHandle = item.getAssigneeActorId() == null ? null
                    : actorRepository.findById(item.getAssigneeActorId())
                            .map(a -> a.getHandle()).orElse(null);
            rows.add(new StackEntryDTO(item.getId(), item.getTitle(), item.getProjectId(),
                    names, item.getPriority(), item.getStatus(), bug, assigneeHandle,
                    waitingOn, waitedBy, !waitingOn.isEmpty(), queuedFor));
            bugActive.put(item.getId(), bug && campaignIds.getOrDefault(item.getId(), List.of())
                    .stream().anyMatch(cid -> !campaignDone.getOrDefault(cid, true)));
            minPosition.put(item.getId(), minPos);
        }

        rows.sort(Comparator
                .comparingInt((StackEntryDTO r) -> Boolean.TRUE.equals(bugActive.get(r.itemId())) ? 0 : 1)
                .thenComparingInt(r -> PRIORITY_RANK.getOrDefault(
                        r.priority() == null ? "" : r.priority().toLowerCase(), 9))
                .thenComparingInt(r -> minPosition.getOrDefault(r.itemId(), Integer.MAX_VALUE))
                .thenComparingLong(StackEntryDTO::itemId));

        return new StackViewDTO(rows,
                "Order: bug of an active campaign first, then priority "
                        + "(urgent>high>medium>low), then queue position, then id — the same "
                        + "rules queue_next applies. waitingOn strings are the 236 gate's own "
                        + "blockers; a row with waitingOn is what a claim would refuse with 409 "
                        + "DEPENDENCY_BLOCKED.");
    }

    private boolean isCampaignDone(Long campaignId) {
        var members = campaignItemRepository.findByCampaignId(campaignId);
        if (members.isEmpty()) {
            return true;
        }
        return members.stream().allMatch(m -> {
            WorkItem w = workItemRepository.findById(m.getWorkItemId()).orElse(null);
            return w == null || WorkItem.STATUS_DONE.equals(w.getStatus())
                    || WorkItem.STATUS_CANCELLED.equals(w.getStatus());
        });
    }

    // ── Write: guarded reorder through the 244 queue labels ───────────────────

    @Transactional
    public ReorderResultDTO reorder(Long projectId, List<Long> itemIds, String username) {
        if (projectId == null) {
            throw new BadRequestException("'projectId' is required");
        }
        if (itemIds == null || itemIds.isEmpty()) {
            throw new BadRequestException("'itemIds' is required — send the desired order"
                    + " of the project's stack items");
        }
        if (itemIds.stream().anyMatch(Objects::isNull)) {
            throw new BadRequestException("'itemIds' must not contain null");
        }
        if (new HashSet<>(itemIds).size() != itemIds.size()) {
            throw new BadRequestException("'itemIds' contains duplicate work item ids");
        }

        Map<Long, Integer> position = new LinkedHashMap<>();
        for (int i = 0; i < itemIds.size(); i++) {
            position.put(itemIds.get(i), i);
        }

        // The guard: no item may land below something it waits for. Both the
        // native 236 edges and the 244 'after:' labels are checked, because the
        // 244 scan honours both and the UI shows both as blockers.
        List<String> violations = new ArrayList<>();
        for (Long itemId : position.keySet()) {
            WorkItem item = workItemRepository.findById(itemId).orElse(null);
            if (item == null) {
                throw new jakarta.persistence.EntityNotFoundException(
                        "Work item not found with id: " + itemId);
            }
            for (WorkItemDependency edge : dependencyRepository.findByWorkItemId(itemId)) {
                Long target = edge.getDependsOnItemId();
                Integer targetPos = position.get(target);
                if (targetPos != null && targetPos > position.get(itemId)) {
                    WorkItem waited = workItemRepository.findById(target).orElse(null);
                    violations.add("item " + itemId + " '" + item.getTitle() + "' waits for item "
                            + target + (waited == null ? "" : " '" + waited.getTitle() + "'")
                            + ", which this order would place after it");
                }
            }
            for (String label : decodeLabels(item.getLabels())) {
                if (!label.startsWith(WorkItemQueueService.AFTER_LABEL_PREFIX)) {
                    continue;
                }
                String ref = label.substring(WorkItemQueueService.AFTER_LABEL_PREFIX.length());
                Long targetId = resolveRef(ref);
                Integer targetPos = targetId == null ? null : position.get(targetId);
                if (targetPos != null && targetPos > position.get(itemId)) {
                    violations.add("item " + itemId + " '" + item.getTitle() + "' waits for '"
                            + ref + "' (after: label), which this order would place after it");
                }
            }
        }
        if (!violations.isEmpty()) {
            throw new IllegalArgumentException(WorkItemDependencyService.DEPENDENCY_BLOCKED
                    + ": reorder refused — " + String.join("; ", violations)
                    + ". Move the item within the range its dependencies allow, or resolve"
                    + " the dependency first.");
        }

        // Apply: every actor queue of this project is re-laid so its members
        // follow the requested relative order; unlisted members keep their
        // relative order and land after the listed ones. The write itself is the
        // existing 244 setQueue — role checks, label rewrite and locking included.
        Map<Long, List<Long>> queues = actorQueuesOfProject(projectId, username);
        for (Map.Entry<Long, List<Long>> queue : queues.entrySet()) {
            List<Long> current = queue.getValue();
            if (current.stream().noneMatch(position::containsKey)) {
                continue; // this queue holds none of the moved items
            }
            List<Long> reordered = new ArrayList<>(current);
            reordered.sort(Comparator.comparingInt(id -> position.getOrDefault(id, Integer.MAX_VALUE)));
            workItemQueueService.setQueue(projectId, queue.getKey(), reordered, username);
        }
        return new ReorderResultDTO(projectId, itemIds, new ArrayList<>(queues.keySet()));
    }

    /** actorId -> queue order (ids by position) for every queue of the project. */
    private Map<Long, List<Long>> actorQueuesOfProject(Long projectId, String username) {
        Map<Long, Map<Integer, Long>> byActor = new LinkedHashMap<>();
        for (WorkItemDTO item : workItemService.listWorkItems(projectId, null, username)) {
            for (String label : item.getLabels() == null ? List.<String>of() : item.getLabels()) {
                if (!label.startsWith(WorkItemQueueService.QUEUE_LABEL_PREFIX)) {
                    continue;
                }
                String[] parts = label.split(":");
                if (parts.length != 3) {
                    continue;
                }
                try {
                    byActor.computeIfAbsent(Long.parseLong(parts[1]), k -> new LinkedHashMap<>())
                            .put(Integer.parseInt(parts[2]), item.getId());
                } catch (NumberFormatException ignored) {
                    // malformed token — ignored, as in the 244 scan
                }
            }
        }
        Map<Long, List<Long>> ordered = new LinkedHashMap<>();
        byActor.forEach((actorId, byPosition) -> {
            List<Map.Entry<Integer, Long>> entries = new ArrayList<>(byPosition.entrySet());
            entries.sort(Map.Entry.comparingByKey());
            ordered.put(actorId, entries.stream().map(Map.Entry::getValue).toList());
        });
        return ordered;
    }

    private Long resolveRef(String ref) {
        try {
            return Long.parseLong(ref);
        } catch (NumberFormatException notAnId) {
            return workItemRepository.findByExternalRef(ref)
                    .map(WorkItem::getId).orElse(null);
        }
    }

    /** Same comma-encoded TEXT labels as everywhere else in the coordination layer. */
    private static List<String> decodeLabels(String labels) {
        if (labels == null || labels.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(labels.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
