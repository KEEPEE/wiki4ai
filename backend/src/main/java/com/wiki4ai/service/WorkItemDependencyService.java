package com.wiki4ai.service;

import com.wiki4ai.model.Campaign;
import com.wiki4ai.model.CampaignDependency;
import com.wiki4ai.model.CampaignItem;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemDependency;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.repository.CampaignDependencyRepository;
import com.wiki4ai.repository.CampaignItemRepository;
import com.wiki4ai.repository.CampaignRepository;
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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Native dependencies and campaigns of the work stack (WIKI4AI-236).
 *
 * <h2>What is native now, and what the label convention still is</h2>
 * WIKI4AI-244 put queue order and dependencies into labels
 * ({@code queue:<actorId>:<n>}, {@code after:<ref>}); that scan stays exactly as
 * it is (D-85). This service adds the native pair — a row that the ready/claim
 * gate enforces, not only the queue scan — and campaigns: named groups of items
 * that may span projects, with campaign-to-campaign dependencies. An item with
 * no native dependency and no campaign membership behaves exactly as before this
 * class existed; that is the compatibility contract of the whole card.
 *
 * <h2>Satisfaction, computed — never written</h2>
 * There is no "release" operation. A dependency is met when the depended-on item
 * is {@code done} or {@code cancelled} — the same vocabulary the {@code after:}
 * scan of 244 uses, so the two conventions cannot disagree about one item. A
 * campaign is done when every member item is done or cancelled; a campaign with
 * no items is vacuously done (nothing to wait for). "Kampaň B sa sama uvoľní po
 * dokončení kampane A" therefore needs no release write: the gate is a read, and
 * finishing A's last item opens B on the next read.
 *
 * <h2>Cycles</h2>
 * Adding {@code A depends on B} is refused with 409 when B already reaches A
 * through existing edges (transitively) — the same for campaigns. The check runs
 * before the insert; the DB cannot express it portably (no WITH RECURSIVE common
 * ground between H2 and Postgres here), so the service is the guard.
 *
 * <h2>Access</h2>
 * Item dependencies are set — and since WIKI4AI-268 removed — by whoever may edit the
 * item's queue: the project owner, an ADMIN user, or an actor with at least
 * {@code planner} — the director role of the card. Whoever may arm a gate may disarm
 * it; the two doors share {@link #requireQueueEdit} so they cannot drift. Campaign
 * membership additionally requires that write role on
 * the ITEM's project, because membership activates a gate on that project's
 * items. Creating a campaign or linking two campaigns requires an authenticated
 * user: a campaign belongs to no single project, so no project role could own
 * the decision; the openness is deliberate and the blast radius is a gate that
 * only ever blocks, never grants.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WorkItemDependencyService {

    /** Stable machine-readable token of the gate's 409, first in the message. */
    public static final String DEPENDENCY_BLOCKED = "DEPENDENCY_BLOCKED";

    /** Stable machine-readable token of a cycle refusal (409). */
    public static final String DEPENDENCY_CYCLE = "DEPENDENCY_CYCLE";

    private final WorkItemRepository workItemRepository;
    private final WorkItemDependencyRepository dependencyRepository;
    private final CampaignRepository campaignRepository;
    private final CampaignItemRepository campaignItemRepository;
    private final CampaignDependencyRepository campaignDependencyRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ProjectActorService projectActorService;
    private final RequestActorResolver requestActorResolver;
    /**
     * WIKI4AI-141: the ADMIN branches of the dependency/queue gates run through
     * {@link EffectiveAdmin#mayActAsAdmin}.
     */
    private final EffectiveAdmin effectiveAdmin;
    /**
     * WIKI4AI-268: removing an edge is a fact about the item, so it lands on the
     * item's append-only timeline ({@code dependency_removed}) in the same
     * transaction as the delete — the single write door of WIKI4AI-145.
     */
    private final WorkItemEventService events;

    // ── Views (read shapes; records serialize as-is) ──────────────────────────

    /** One depended-on item with whether the gate sees it as met. */
    public record DependencyView(Long id, String title, String status, boolean satisfied) {
    }

    /**
     * Everything the gate knows about one item.
     *
     * <p>{@code warnings} is the advisory channel added by WIKI4AI-263 and widened by
     * WIKI4AI-268: non-null only on the POST that just created an edge whose target
     * looks like an epic (see {@link #epicWarnings}) or that crosses a parent/child
     * pair (see {@link #parentDependencyWarnings}). It is null-and-omitted everywhere
     * else — the record is {@code @JsonInclude(NON_NULL)} and every other component of
     * this view is always non-null, so every response that existed before this field is
     * byte-for-byte what it was.
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record DependenciesView(Long workItemId, List<DependencyView> dependsOn,
                                   List<Long> campaignIds, List<String> campaignBlockers,
                                   List<String> warnings) {

        /** The same view with advisory warnings attached (WIKI4AI-263). */
        public DependenciesView withWarnings(List<String> warnings) {
            return new DependenciesView(workItemId, dependsOn, campaignIds, campaignBlockers,
                    warnings == null || warnings.isEmpty() ? null : List.copyOf(warnings));
        }
    }

    /** A campaign with its computed state. */
    public record CampaignView(Long id, String name, long itemCount, long doneCount,
                               boolean done, List<String> dependsOnCampaigns) {
    }

    /** One campaign member; title is withheld when the item's project is private to the caller. */
    public record CampaignItemView(Long id, String title, String status, boolean visible) {
    }

    /** A campaign in full: members, its own dependencies, and what gates it. */
    public record CampaignDetailView(Long id, String name, List<CampaignItemView> items,
                                     List<String> dependsOnCampaigns, List<String> blockedByCampaigns,
                                     boolean done) {
    }

    // ── The gate (called by WorkItemService on ready/claim, and by the 244 scan) ──

    /**
     * Why this item cannot move right now, as human-readable blocker strings;
     * empty means the native gate is open. An item with no dependencies and no
     * campaign membership costs two indexed reads and returns empty — the
     * pre-236 behaviour, unchanged.
     */
    public List<String> unmetBlockers(Long workItemId) {
        List<String> blockers = new ArrayList<>(itemBlockers(workItemId));
        blockers.addAll(campaignBlockers(workItemId));
        return blockers;
    }

    /**
     * The gate as an endpoint-shaped refusal: throws the 409 whose message lists
     * every blocker. {@code action} names what the caller was trying to do
     * ("enter status 'ready'", "be claimed") so the message is an instruction.
     */
    public void requireGateSatisfied(Long workItemId, String action) {
        List<String> blockers = unmetBlockers(workItemId);
        if (blockers.isEmpty()) {
            return;
        }
        throw new IllegalArgumentException(DEPENDENCY_BLOCKED + ": work item " + workItemId
                + " cannot " + action + " — unmet dependencies: " + String.join("; ", blockers)
                + ". A dependency is met when the depended-on item is 'done' or 'cancelled';"
                + " a campaign is done when all of its items are.");
    }

    private List<String> itemBlockers(Long workItemId) {
        List<String> blockers = new ArrayList<>();
        for (WorkItemDependency dep : dependencyRepository.findByWorkItemId(workItemId)) {
            WorkItem target = workItemRepository.findById(dep.getDependsOnItemId()).orElse(null);
            if (target == null) {
                // The cascade of V34 removes the row with the item; reaching here
                // means a race deleted it mid-request — name it, never ignore it.
                blockers.add("item " + dep.getDependsOnItemId() + " (dependency target) no longer exists");
                continue;
            }
            if (!isSatisfied(target.getStatus())) {
                blockers.add("item " + target.getId() + " '" + target.getTitle()
                        + "' is " + target.getStatus());
            }
        }
        return blockers;
    }

    /** Campaign gates acting on this item through its memberships. */
    private List<String> campaignBlockers(Long workItemId) {
        List<String> blockers = new ArrayList<>();
        for (CampaignItem membership : campaignItemRepository.findByWorkItemId(workItemId)) {
            Campaign own = campaignRepository.findById(membership.getCampaignId()).orElse(null);
            if (own == null) {
                continue;
            }
            for (CampaignDependency link : campaignDependencyRepository
                    .findByCampaignId(own.getId())) {
                Campaign waited = campaignRepository.findById(link.getDependsOnCampaignId())
                        .orElse(null);
                if (waited == null || isCampaignDone(waited)) {
                    continue;
                }
                long total = campaignItemRepository.findByCampaignId(waited.getId()).size();
                long done = campaignItemRepository.findByCampaignId(waited.getId()).stream()
                        .filter(m -> {
                            WorkItem w = workItemRepository.findById(m.getWorkItemId()).orElse(null);
                            return w != null && isSatisfied(w.getStatus());
                        })
                        .count();
                blockers.add("campaign '" + waited.getName() + "' is not done ("
                        + done + "/" + total + " items done) [via campaign '"
                        + own.getName() + "']");
            }
        }
        return blockers;
    }

    /** done or cancelled — the same vocabulary as the after: scan of 244. */
    private boolean isSatisfied(String status) {
        return WorkItem.STATUS_DONE.equals(status) || WorkItem.STATUS_CANCELLED.equals(status);
    }

    /** A campaign is done when every member item is satisfied; empty is vacuously done. */
    private boolean isCampaignDone(Campaign campaign) {
        for (CampaignItem membership : campaignItemRepository.findByCampaignId(campaign.getId())) {
            WorkItem item = workItemRepository.findById(membership.getWorkItemId()).orElse(null);
            if (item != null && !isSatisfied(item.getStatus())) {
                return false;
            }
        }
        return true;
    }

    // ── Item dependencies: write (POST to add, DELETE to remove — WIKI4AI-268) ──

    /**
     * Add "workItemId depends on dependsOnItemId". Idempotent: an existing pair
     * returns the current view. Self-dependency is 400, an unknown target is 404,
     * a cycle is 409 naming {@value #DEPENDENCY_CYCLE}.
     */
    @Transactional
    public DependenciesView addDependency(Long workItemId, Long dependsOnItemId, String username) {
        User user = requireUser(username);
        WorkItem item = requireVisibleItem(workItemId, user);
        requireQueueEdit(item.getProjectId(), user,
                "set dependencies on items of");
        if (dependsOnItemId == null) {
            throw new BadRequestException("'dependsOnItemId' is required");
        }
        if (dependsOnItemId.equals(workItemId)) {
            throw new BadRequestException("A work item cannot depend on itself");
        }
        WorkItem target = workItemRepository.findById(dependsOnItemId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Dependency target work item not found with id: " + dependsOnItemId));
        requireNoItemCycle(workItemId, dependsOnItemId);
        if (dependencyRepository.findByWorkItemIdAndDependsOnItemId(workItemId, dependsOnItemId)
                .isEmpty()) {
            Long actorId = requestActorResolver.currentAttributionActorId(username);
            dependencyRepository.save(WorkItemDependency.builder()
                    .workItemId(workItemId)
                    .dependsOnItemId(dependsOnItemId)
                    .createdByActorId(actorId)
                    .build());
        }
        // WIKI4AI-263: the edge is created whatever the target looks like — a hard edge
        // onto an epic is legal, and refusing it would break a stack that is already
        // built that way. What the caller learns, in the same response, is that the
        // gate it just armed will hold until an epic finishes, and what the softer
        // instruments are. Computed AFTER the insert so the dependents count includes
        // the edge just made.
        // WIKI4AI-268 adds a second advisory over the same channel: an edge across a
        // parent/child pair — in either direction — is the deadlock shape of the
        // incident this card ends, and the caller learns it while the edge is made.
        List<String> warnings = new ArrayList<>(epicWarnings(target));
        warnings.addAll(parentDependencyWarnings(item, target));
        DependenciesView view = dependenciesOf(workItemId, username);
        return warnings.isEmpty() ? view : view.withWarnings(warnings);
    }

    /**
     * Remove the edge "workItemId depends on dependsOnItemId" (WIKI4AI-268).
     *
     * <p>The card's reason for existing: WIKI4AI-236 made the gate a read and gave
     * no door back out. {@code POST …/dependencies} with an empty list is 400, and
     * there was no DELETE at all — a wrongly armed edge could only be retired by
     * cancelling one of the two items, which is how a slice depending on its own
     * epic deadlocked a whole stack (MyHood, WI 124 → 56). Removing an edge opens the
     * gate the same read that closed it: the next ready/claim check simply sees fewer
     * blockers, and an item whose last unmet edge was just removed moves
     * {@code backlog → ready} on the next ordinary PUT. No release write happens
     * anywhere, exactly as satisfaction never did.</p>
     *
     * <p>Access is the rule of {@link #addDependency}, unchanged: the project owner,
     * an ADMIN user, or an actor with at least {@code planner} — whoever may arm the
     * gate may disarm it. A foreign private item is 404 (existence not revealed).</p>
     *
     * <p>A missing edge is 404, not a silent 204: the coordination API's convention
     * for an addressed resource that does not exist ({@code reservation_release},
     * comment retract, change mirror all answer 404 — "an id that does not exist is
     * 404, not a silent success"). The delete is not idempotent in its answer, only
     * in its effect: the second call changes nothing and says so honestly.</p>
     *
     * <p>No cycle check: removing an edge cannot create a cycle. The removal is
     * recorded on the item's timeline as {@code dependency_removed} in this same
     * transaction (WIKI4AI-145's rule: the audit row and the change share one commit).</p>
     */
    @Transactional
    public void removeDependency(Long workItemId, Long dependsOnItemId, String username) {
        User user = requireUser(username);
        WorkItem item = requireVisibleItem(workItemId, user);
        requireQueueEdit(item.getProjectId(), user, "set dependencies on items of");
        WorkItemDependency edge = dependencyRepository
                .findByWorkItemIdAndDependsOnItemId(workItemId, dependsOnItemId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Dependency " + workItemId + " -> " + dependsOnItemId
                                + " does not exist (no such edge on work item " + workItemId + ")"));
        dependencyRepository.delete(edge);
        // The target's title is a fact worth keeping after the target may be gone;
        // read it while it is still readable. A target deleted under the request
        // (the cascade of V34) simply leaves the payload with the id.
        String targetTitle = workItemRepository.findById(dependsOnItemId)
                .map(WorkItem::getTitle).orElse(null);
        Long actorId = requestActorResolver.currentAttributionActorId(username);
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("depends_on_item_id", dependsOnItemId);
        if (targetTitle != null) {
            payload.put("depends_on_title", targetTitle);
        }
        events.record(workItemId, actorId, WorkItemEvent.EVENT_DEPENDENCY_REMOVED,
                null, null, payload);
    }

    /** The full native view of one item: dependencies, memberships, campaign gates. */
    public DependenciesView dependenciesOf(Long workItemId, String username) {
        WorkItem item = requireVisibleItem(workItemId, requireUser(username));
        List<DependencyView> dependsOn = new ArrayList<>();
        for (WorkItemDependency dep : dependencyRepository.findByWorkItemId(item.getId())) {
            WorkItem target = workItemRepository.findById(dep.getDependsOnItemId()).orElse(null);
            dependsOn.add(new DependencyView(dep.getDependsOnItemId(),
                    target == null ? null : target.getTitle(),
                    target == null ? "missing" : target.getStatus(),
                    target != null && isSatisfied(target.getStatus())));
        }
        List<Long> campaignIds = campaignItemRepository.findByWorkItemId(item.getId()).stream()
                .map(CampaignItem::getCampaignId).toList();
        return new DependenciesView(item.getId(), dependsOn, campaignIds,
                campaignBlockers(item.getId()), null);
    }

    // ── WIKI4AI-263: the epic advisory ─────────────────────────────────────────

    /**
     * Machine-readable token of the epic advisory, first word of the warning — the
     * same convention as {@value #DEPENDENCY_BLOCKED} and the other gate tokens, so an
     * agent can branch on it without string-matching a sentence.
     */
    public static final String EPIC_DEPENDENCY = "EPIC_DEPENDENCY:";

    /**
     * How many items depending on one target make it epic-shaped even with no label
     * and no children. Three is the number from the incident's own shape (a dozen
     * cards waiting on one card); below it, "many things wait on this one" is just a
     * normal hub, and an advisory that fires on normal hubs is an advisory agents
     * learn to ignore.
     */
    static final int EPIC_DEPENDENT_THRESHOLD = 3;

    /**
     * Why a dependency target looks like an epic, and what the softer instruments are.
     *
     * <p>The incident (MyHood, 2026-11-24): a dozen cards carried a native dependsOn
     * edge onto an epic. The gate of WIKI4AI-236 did exactly what it was built to do —
     * and held all dozen until the epic finished, which for an epic is weeks. Nobody
     * who added the edges was told they were arming a gate with an epic-shaped release
     * condition; the queue label {@code after:<ref>} (WIKI4AI-244) orders the same
     * intent without ever blocking ready or claim.
     *
     * <p>There is no epic entity in wiki4ai — an epic is a convention (a label, a
     * parent of children, a card many cards wait on), so detection is a heuristic over
     * exactly those three facts, and the warning names which of them it saw. A target
     * matching none of them gets no warning and the response is byte-identical to the
     * pre-263 one.
     */
    private List<String> epicWarnings(WorkItem target) {
        List<String> reasons = new ArrayList<>();
        for (String label : splitLabels(target.getLabels())) {
            String token = label.toLowerCase(java.util.Locale.ROOT);
            if (token.equals("epic") || token.endsWith(":epic")) {
                reasons.add("label '" + label + "'");
                break;
            }
        }
        List<WorkItem> children = workItemRepository.findByParentId(target.getId());
        if (!children.isEmpty()) {
            reasons.add(children.size() + " child item(s) via parent_id");
        }
        long dependents = dependencyRepository.findByDependsOnItemId(target.getId()).size();
        if (dependents >= EPIC_DEPENDENT_THRESHOLD) {
            reasons.add(dependents + " items now depend on it");
        }
        if (reasons.isEmpty()) {
            return List.of();
        }
        return List.of(EPIC_DEPENDENCY + " item " + target.getId() + " '" + target.getTitle()
                + "' looks like an epic (" + String.join(", ", reasons) + "). A native"
                + " dependsOn edge gates ready and claim of every dependent until this"
                + " item is done or cancelled (WIKI4AI-236) — for an epic that is a long"
                + " wait nobody chose consciously. Softer instruments: the queue label"
                + " 'after:<ref>' (WIKI4AI-244) orders the stack without blocking"
                + " ready/claim, and when the epic's work is finished an ADMIN can close"
                + " it in one call (PUT status=done from 'ready', WIKI4AI-263) — every"
                + " dependent unlocks on the next gate read. The edge was created; this"
                + " is advisory.");
    }

    /**
     * Machine-readable token of the parent/child advisory, first word of the warning —
     * the same convention as {@value #EPIC_DEPENDENCY} (WIKI4AI-268).
     */
    public static final String PARENT_DEPENDENCY = "PARENT_DEPENDENCY:";

    /**
     * Why an edge across a parent/child pair is the deadlock shape, whichever way it
     * points (WIKI4AI-268).
     *
     * <p>The incident this card ends (MyHood, 2026-11): item 124 carried a native
     * dependsOn edge onto item 56 — its own epic. The gate of 236 held 124 until 56
     * finished; the epic convention holds an epic until its slices finish. Child waits
     * for parent by the edge, parent waits for child by the convention: a cycle no
     * gate can open, and in 236 no door to remove the edge existed.</p>
     *
     * <p>The mirror direction is named too: a parent gated on its own child, with the
     * same convention pulling the other way, is the same cycle seen from the other
     * end. Both are advisory, never a refusal — parent/child plus dependsOn is a
     * legitimate shape when nobody reads the epic convention into the parent (the
     * parent may be a plain grouping), and refusing it would break stacks that
     * already work. What the caller gets is the shape named while it is being made,
     * and the DELETE that undoes it.</p>
     *
     * <p>Scope is the direct parent/child pair, both directions. A transitive walk of
     * parent links mixed with dependsOn edges would name cycles the caller did not
     * create with this one edge; the pair is what the incident showed and what the
     * caller can act on.</p>
     */
    private List<String> parentDependencyWarnings(WorkItem item, WorkItem target) {
        if (target.getId().equals(item.getParentId())) {
            return List.of(PARENT_DEPENDENCY + " item " + item.getId() + " now depends on its own"
                    + " parent " + target.getId() + " '" + target.getTitle() + "' (parent_id of "
                    + item.getId() + " is " + target.getId() + "). This is the deadlock shape of"
                    + " WIKI4AI-268: the native edge makes the child wait for the parent, and the"
                    + " epic convention makes a parent wait for its slices — the two waits form a"
                    + " cycle the ready/claim gate cannot open. Undo it with DELETE"
                    + " /api/v1/work-items/" + item.getId() + "/dependencies/" + target.getId()
                    + ", or order the stack with the soft 'after:<ref>' label (WIKI4AI-244), which"
                    + " never blocks ready or claim. The edge was created; this is advisory.");
        }
        if (target.getParentId() != null && target.getParentId().equals(item.getId())) {
            return List.of(PARENT_DEPENDENCY + " item " + item.getId() + " now depends on its own"
                    + " child " + target.getId() + " '" + target.getTitle() + "' (parent_id of "
                    + target.getId() + " is " + item.getId() + "). A parent gated on its own child,"
                    + " read together with the convention that a parent finishes when its children"
                    + " do, is the same parent/dependsOn cycle of WIKI4AI-268 seen from the other"
                    + " side. Undo it with DELETE /api/v1/work-items/" + item.getId()
                    + "/dependencies/" + target.getId() + ", or use the soft 'after:<ref>' label"
                    + " (WIKI4AI-244). The edge was created; this is advisory.");
        }
        return List.of();
    }

    /** The TEXT labels column decoded: {@code "a,b,c"} (same encoding as WorkItemService). */
    private static List<String> splitLabels(String labels) {
        if (labels == null || labels.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : labels.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    /** BFS over existing "depends on" edges: reaching the source means the new edge closes a cycle. */
    private void requireNoItemCycle(Long workItemId, Long dependsOnItemId) {
        Set<Long> seen = new HashSet<>();
        Deque<Long> stack = new ArrayDeque<>();
        stack.push(dependsOnItemId);
        while (!stack.isEmpty()) {
            Long node = stack.pop();
            if (node.equals(workItemId)) {
                throw new IllegalArgumentException(DEPENDENCY_CYCLE + ": adding dependency "
                        + workItemId + " -> " + dependsOnItemId + " would close a cycle; "
                        + dependsOnItemId + " already depends (transitively) on " + workItemId + ".");
            }
            if (!seen.add(node)) {
                continue;
            }
            for (WorkItemDependency dep : dependencyRepository.findByWorkItemId(node)) {
                stack.push(dep.getDependsOnItemId());
            }
        }
    }

    // ── Campaigns ─────────────────────────────────────────────────────────────

    @Transactional
    public CampaignView createCampaign(String name, String username) {
        requireUser(username);
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty()) {
            throw new BadRequestException("'name' is required");
        }
        if (campaignRepository.findByName(clean).isPresent()) {
            throw new IllegalArgumentException("Campaign '" + clean + "' already exists");
        }
        Long actorId = requestActorResolver.currentAttributionActorId(username);
        Campaign saved = campaignRepository.save(Campaign.builder()
                .name(clean)
                .createdByUserId(userIdOf(username))
                .createdByActorId(actorId)
                .build());
        return campaignView(saved);
    }

    public List<CampaignView> listCampaigns(String username) {
        requireUser(username);
        return campaignRepository.findAllByOrderByIdAsc().stream()
                .map(this::campaignView)
                .toList();
    }

    public CampaignDetailView campaignDetail(Long campaignId, String username) {
        User user = requireUser(username);
        Campaign campaign = requireCampaign(campaignId);
        List<CampaignItemView> items = new ArrayList<>();
        for (CampaignItem membership : campaignItemRepository.findByCampaignId(campaign.getId())) {
            WorkItem item = workItemRepository.findById(membership.getWorkItemId()).orElse(null);
            if (item == null) {
                continue;
            }
            boolean visible;
            try {
                requireVisibleProject(item.getProjectId(), user);
                visible = true;
            } catch (EntityNotFoundException hidden) {
                visible = false; // private to the caller: id and status only, no title
            }
            items.add(new CampaignItemView(item.getId(),
                    visible ? item.getTitle() : null, item.getStatus(), visible));
        }
        List<String> dependsOn = campaignDependencyRepository
                .findByCampaignId(campaign.getId()).stream()
                .map(link -> campaignRepository.findById(link.getDependsOnCampaignId())
                        .map(Campaign::getName).orElse("?"))
                .toList();
        List<String> blockedBy = new ArrayList<>();
        for (CampaignDependency link : campaignDependencyRepository
                .findByCampaignId(campaign.getId())) {
            Campaign waited = campaignRepository.findById(link.getDependsOnCampaignId())
                    .orElse(null);
            if (waited != null && !isCampaignDone(waited)) {
                blockedBy.add(waited.getName());
            }
        }
        return new CampaignDetailView(campaign.getId(), campaign.getName(), items,
                dependsOn, blockedBy, isCampaignDone(campaign));
    }

    /**
     * Add an item to a campaign. Requires write on the ITEM's project (planner+):
     * membership activates a gate on that project's items, so the project's
     * director decides, not any campaign author. Idempotent.
     */
    @Transactional
    public CampaignDetailView addCampaignItem(Long campaignId, Long workItemId, String username) {
        User user = requireUser(username);
        Campaign campaign = requireCampaign(campaignId);
        if (workItemId == null) {
            throw new BadRequestException("'workItemId' is required");
        }
        WorkItem item = requireVisibleItem(workItemId, user);
        requireQueueEdit(item.getProjectId(), user, "add items of");
        if (campaignItemRepository.findByCampaignIdAndWorkItemId(campaign.getId(), workItemId)
                .isEmpty()) {
            campaignItemRepository.save(CampaignItem.builder()
                    .campaignId(campaign.getId())
                    .workItemId(workItemId)
                    .build());
        }
        return campaignDetail(campaignId, username);
    }

    /** Campaign B waits for campaign A. Cycle-checked like item edges. Idempotent. */
    @Transactional
    public CampaignDetailView addCampaignDependency(Long campaignId, Long dependsOnCampaignId,
                                                    String username) {
        requireUser(username);
        Campaign campaign = requireCampaign(campaignId);
        if (dependsOnCampaignId == null) {
            throw new BadRequestException("'dependsOnCampaignId' is required");
        }
        if (dependsOnCampaignId.equals(campaignId)) {
            throw new BadRequestException("A campaign cannot depend on itself");
        }
        Campaign waited = requireCampaign(dependsOnCampaignId);
        requireNoCampaignCycle(campaign.getId(), waited.getId());
        if (campaignDependencyRepository
                .findByCampaignIdAndDependsOnCampaignId(campaign.getId(), waited.getId())
                .isEmpty()) {
            campaignDependencyRepository.save(CampaignDependency.builder()
                    .campaignId(campaign.getId())
                    .dependsOnCampaignId(waited.getId())
                    .build());
        }
        return campaignDetail(campaignId, username);
    }

    private void requireNoCampaignCycle(Long campaignId, Long dependsOnCampaignId) {
        Set<Long> seen = new HashSet<>();
        Deque<Long> stack = new ArrayDeque<>();
        stack.push(dependsOnCampaignId);
        while (!stack.isEmpty()) {
            Long node = stack.pop();
            if (node.equals(campaignId)) {
                throw new IllegalArgumentException(DEPENDENCY_CYCLE + ": campaign dependency "
                        + campaignId + " -> " + dependsOnCampaignId + " would close a cycle.");
            }
            if (!seen.add(node)) {
                continue;
            }
            for (CampaignDependency link : campaignDependencyRepository.findByCampaignId(node)) {
                stack.push(link.getDependsOnCampaignId());
            }
        }
    }

    private CampaignView campaignView(Campaign campaign) {
        List<CampaignItem> members = campaignItemRepository.findByCampaignId(campaign.getId());
        long done = members.stream().filter(m -> {
            WorkItem w = workItemRepository.findById(m.getWorkItemId()).orElse(null);
            return w != null && isSatisfied(w.getStatus());
        }).count();
        List<String> dependsOn = campaignDependencyRepository
                .findByCampaignId(campaign.getId()).stream()
                .map(link -> campaignRepository.findById(link.getDependsOnCampaignId())
                        .map(Campaign::getName).orElse("?"))
                .toList();
        return new CampaignView(campaign.getId(), campaign.getName(), members.size(), done,
                isCampaignDone(campaign), dependsOn);
    }

    // ── Access (SPEC rule 7: the rule lives here, once) ───────────────────────

    private User requireUser(String username) {
        User user = userRepository.findByUsername(username).orElse(null);
        if (user == null) {
            throw new AccessDeniedException("Authentication required");
        }
        return user;
    }

    private Long userIdOf(String username) {
        return userRepository.findByUsername(username).map(User::getId).orElse(null);
    }

    /** A foreign private item is 404 — existence is not revealed (SPEC rule 7). */
    private WorkItem requireVisibleItem(Long workItemId, User user) {
        if (workItemId == null) {
            throw new EntityNotFoundException("Work item not found with id: null");
        }
        WorkItem item = workItemRepository.findById(workItemId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Work item not found with id: " + workItemId));
        requireVisibleProject(item.getProjectId(), user);
        return item;
    }

    private Project requireVisibleProject(Long projectId, User user) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Project not found with id: " + projectId));
        if (Project.VISIBILITY_PRIVATE.equals(project.getVisibility())) {
            boolean isOwner = project.getOwner() != null && user != null
                    && user.getId() != null && user.getId().equals(project.getOwner().getId());
            if (!isOwner && !effectiveAdmin.mayActAsAdmin(user)) {
                throw new EntityNotFoundException("Project not found with id: " + projectId);
            }
        }
        return project;
    }

    /** Owner, ADMIN user, or an actor holding at least 'planner' — the director rule of 244. */
    private void requireQueueEdit(Long projectId, User user, String what) {
        Long callerActorId = requestActorResolver.currentAttributionActorId(
                user == null ? null : user.getUsername());
        if (user != null) {
            Project project = projectRepository.findById(projectId).orElse(null);
            boolean isOwner = project != null && project.getOwner() != null
                    && user.getId() != null && user.getId().equals(project.getOwner().getId());
            if (isOwner || effectiveAdmin.mayActAsAdmin(user)) {
                return;
            }
        }
        if (projectActorService.hasAtLeast(projectId, callerActorId, ProjectActor.ROLE_PLANNER)) {
            return;
        }
        throw new AccessDeniedException("Only the project owner, an ADMIN user, or an actor with"
                + " at least the '" + ProjectActor.ROLE_PLANNER + "' role can " + what
                + " this project");
    }

    private Campaign requireCampaign(Long campaignId) {
        if (campaignId == null) {
            throw new EntityNotFoundException("Campaign not found with id: null");
        }
        return campaignRepository.findById(campaignId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Campaign not found with id: " + campaignId));
    }
}
