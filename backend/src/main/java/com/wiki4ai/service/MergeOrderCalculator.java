package com.wiki4ai.service;

import com.wiki4ai.model.WorkItemChange;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Derived merge readiness over the mirrored columns of {@link WorkItemChange}
 * (WIKI4AI-230, part 4b).
 * <p>
 * The model's own javadoc says the answer "whether a change may be merged" is
 * derived "in the service where all of it is visible", and that cycles in
 * {@code depends_on_change_id} are rejected here because the DB only rejects
 * self-dependency. This class is where both of those promises are kept. It is
 * pure: no HTTP, no database, no clock — the adapter writes the mirrored
 * columns, the review comments become {@link ReviewVerdict}s, and this turns the
 * two into an order.
 *
 * <h2>Rules, stated so a reviewer can disagree</h2>
 * <ol>
 *   <li><b>CI must be green.</b> {@code success} passes; {@code failed},
 *       {@code running} and {@code unknown} do not. Unknown fails closed —
 *       D-93/D-96 make a green pipeline a precondition for merging, and "we
 *       could not read it" is not green.</li>
 *   <li><b>Conflicts block.</b></li>
 *   <li><b>Review must be cleared</b> ({@code ok} or {@code ok-with-notes});
 *       a blocker or no review at all does not clear.</li>
 *   <li><b>A dependency is satisfied when it is merged, or when it is itself
 *       ready and appears earlier in the plan.</b> That is what makes the plan
 *       an order rather than a yes/no, and it is the acceptance sentence
 *       ("!6 → !7"). A dependency that is {@code closed} can never satisfy
 *       anything.</li>
 *   <li><b>A stale base does not block by default.</b> {@code behindMain > 0} is
 *       reported in {@link MergePlan#staleBase()} and nothing more. D-99 (WI 6 #893)
 *       settled the question with data instead of a default: a project can set
 *       {@code requireUpToDateBase}, and then — and only then — a stale base is a
 *       gate ({@link MergeGate#STALE_BASE_REQUIRED}) rather than a note. The
 *       two-argument {@code plan} keeps the old behaviour, so nothing that did not
 *       opt in changes meaning.</li>
 *   <li><b>A cycle is its own gate.</b> Nothing in a cycle can be first, so the
 *       whole cycle is reported instead of the calculator looping.</li>
 * </ol>
 */
public final class MergeOrderCalculator {

    private MergeOrderCalculator() {
    }

    /**
     * @param changes  the changes of one work item (ids must be set; unsaved
     *                 changes without an id are skipped, because a dependency
     *                 cannot point at an id that does not exist yet)
     * @param verdicts change id → the reviewer's verdict; absent means
     *                 {@link ReviewVerdict#NONE}
     */
    public static MergePlan plan(List<WorkItemChange> changes, Map<Long, ReviewVerdict> verdicts) {
        return plan(changes, verdicts, false);
    }

    /**
     * @param requireUpToDateBase the project's D-99 policy. False (the default and
     *                            the two-argument overload) reports a stale base;
     *                            true turns it into {@link MergeGate#STALE_BASE_REQUIRED},
     *                            which also stops it satisfying anything that depends
     *                            on it — a change that may not merge cannot unblock
     *                            another.
     */
    public static MergePlan plan(List<WorkItemChange> changes, Map<Long, ReviewVerdict> verdicts,
                                 boolean requireUpToDateBase) {
        Map<Long, WorkItemChange> byId = new LinkedHashMap<>();
        for (WorkItemChange change : changes) {
            if (change != null && change.getId() != null) {
                byId.put(change.getId(), change);
            }
        }

        // Čo už je zmerané, vieme priamo zo stavu; to, čo zmerané ešte nie je,
        // sa rozhodne až fixpointom nižšie.
        Set<Long> merged = new LinkedHashSet<>();
        for (WorkItemChange change : byId.values()) {
            if (WorkItemChange.STATE_MERGED.equals(change.getState())) {
                merged.add(change.getId());
            }
        }

        Map<Long, MergeGate> gates = new LinkedHashMap<>();
        for (WorkItemChange change : byId.values()) {
            gates.put(change.getId(), firstHardGate(change, byId, merged, verdicts, requireUpToDateBase));
        }

        // Fixpoint: a change whose only remaining problem is an unmerged
        // dependency becomes ready once that dependency is merged or ready.
        // Each round can only turn DEPENDENCY_UNMET into READY, so this
        // terminates in at most |changes| rounds.
        boolean changed = true;
        while (changed) {
            changed = false;
            for (WorkItemChange change : byId.values()) {
                if (gates.get(change.getId()) != MergeGate.DEPENDENCY_UNMET) {
                    continue;
                }
                Long dep = change.getDependsOnChangeId();
                if (dep != null && satisfies(dep, gates, byId)) {
                    gates.put(change.getId(), MergeGate.READY);
                    changed = true;
                }
            }
        }

        List<Long> cycle = findCycles(byId, gates);
        for (Long id : cycle) {
            gates.put(id, MergeGate.CYCLE);
        }

        List<Long> order = orderReadyFirst(byId, gates);
        List<Long> now = new ArrayList<>();
        // Zaostalý základ sa hlásí pre všetky otvorené zmeny, nie len pre tie, čo
        // prešli do poradia: keby sa hlásil len pre pripravené, projekt, ktorý si
        // vyžiadal aktuálny základ (D-99), by prestal vlastnú blokujúcu vec reportovať.
        List<Long> stale = new ArrayList<>();
        for (WorkItemChange change : byId.values()) {
            if (change.getBehindMain() > 0
                    && !WorkItemChange.STATE_MERGED.equals(change.getState())) {
                stale.add(change.getId());
            }
        }
        for (Long id : order) {
            WorkItemChange change = byId.get(id);
            Long dep = change.getDependsOnChangeId();
            boolean depMerged = dep == null || gates.get(dep) == MergeGate.MERGED;
            if (depMerged) {
                now.add(id);
            }
        }
        return new MergePlan(order, now, gates, stale, cycle);
    }

    /** The first reason this change cannot merge, ignoring dependency order. */
    private static MergeGate firstHardGate(WorkItemChange change,
                                           Map<Long, WorkItemChange> byId,
                                           Set<Long> merged,
                                           Map<Long, ReviewVerdict> verdicts,
                                           boolean requireUpToDateBase) {
        if (WorkItemChange.STATE_MERGED.equals(change.getState())) {
            return MergeGate.MERGED;
        }
        if (WorkItemChange.STATE_CLOSED.equals(change.getState())) {
            return MergeGate.CLOSED;
        }
        if (change.isHasConflicts()) {
            return MergeGate.CONFLICTS;
        }
        switch (change.getCiStatus() == null ? WorkItemChange.CI_UNKNOWN : change.getCiStatus()) {
            case WorkItemChange.CI_SUCCESS:
                break;
            case WorkItemChange.CI_FAILED:
                return MergeGate.CI_FAILED;
            case WorkItemChange.CI_RUNNING:
                return MergeGate.CI_PENDING;
            default:
                return MergeGate.CI_UNKNOWN;
        }
        ReviewVerdict verdict = verdicts == null ? ReviewVerdict.NONE
                : verdicts.getOrDefault(change.getId(), ReviewVerdict.NONE);
        if (verdict == ReviewVerdict.BLOCKER) {
            return MergeGate.REVIEW_BLOCKER;
        }
        if (!verdict.isCleared()) {
            return MergeGate.REVIEW_PENDING;
        }
        if (requireUpToDateBase && change.getBehindMain() > 0) {
            // D-99: the project asked for an up-to-date base. Checked before the
            // dependency, because rebasing is something the agent can do now, while an
            // unmerged dependency is something it can only wait for.
            return MergeGate.STALE_BASE_REQUIRED;
        }
        Long dep = change.getDependsOnChangeId();
        if (dep == null) {
            return MergeGate.READY;
        }
        if (!byId.containsKey(dep)) {
            // A dependency outside this work item's set cannot be verified from
            // here. Saying so beats pretending it is satisfied.
            return MergeGate.DEPENDENCY_UNMET;
        }
        // Whether the dependency is already merged is known from its state, so it
        // does not depend on gates computed later in this pass.
        return merged.contains(dep) ? MergeGate.READY : MergeGate.DEPENDENCY_UNMET;
    }

    private static boolean satisfies(Long dep, Map<Long, MergeGate> gates,
                                     Map<Long, WorkItemChange> byId) {
        // Only a dependency that is merged, or ready and therefore merged earlier
        // in this plan, counts. A dependency that is not in this set at all is
        // NOT satisfied: firstHardGate says so out loud, and a fixpoint that
        // quietly disagreed with the first pass would turn "I cannot verify this"
        // into "this is fine" — which is exactly how a broken main gets merged.
        MergeGate gate = gates.get(dep);
        return gate == MergeGate.MERGED || gate == MergeGate.READY;
    }

    /** Ready changes, dependencies before dependents. Stable on insertion order. */
    private static List<Long> orderReadyFirst(Map<Long, WorkItemChange> byId,
                                              Map<Long, MergeGate> gates) {
        List<Long> out = new ArrayList<>();
        Set<Long> emitted = new LinkedHashSet<>();
        int guard = byId.size() + 1;
        boolean progress = true;
        while (progress && out.size() < byId.size()) {
            progress = false;
            for (Long id : byId.keySet()) {
                if (gates.get(id) != MergeGate.READY || emitted.contains(id)) {
                    continue;
                }
                Long dep = byId.get(id).getDependsOnChangeId();
                boolean depEmitted = dep == null
                        || gates.get(dep) == MergeGate.MERGED || emitted.contains(dep);
                if (depEmitted) {
                    out.add(id);
                    emitted.add(id);
                    progress = true;
                }
            }
            if (!progress && --guard < 0) {
                break; // a cycle that survived the fixpoint; reported separately
            }
        }
        return out;
    }

    /**
     * Ids whose dependency chain loops. Colour-marked DFS: white = not visited,
     * grey = on the current path, black = finished. A dependency on a grey node
     * is a back edge, and the loop is the part of the path from that node.
     * <p>
     * Merged and closed changes end the walk: a loop that runs into a merged
     * change is not a loop, it is a satisfied dependency.
     */
    private static List<Long> findCycles(Map<Long, WorkItemChange> byId, Map<Long, MergeGate> gates) {
        Set<Long> cyclic = new LinkedHashSet<>();
        Map<Long, Integer> color = new HashMap<>();
        Deque<Long> path = new ArrayDeque<>();
        for (Long start : byId.keySet()) {
            if (color.containsKey(start)) {
                continue;
            }
            walk(start, byId, gates, color, path, cyclic);
        }
        return new ArrayList<>(cyclic);
    }

    private static void walk(Long id, Map<Long, WorkItemChange> byId, Map<Long, MergeGate> gates,
                             Map<Long, Integer> color, Deque<Long> path, Set<Long> cyclic) {
        color.put(id, 1);
        path.push(id);
        Long dep = byId.get(id).getDependsOnChangeId();
        if (dep != null && byId.containsKey(dep)) {
            MergeGate depGate = gates.get(dep);
            if (depGate != MergeGate.MERGED && depGate != MergeGate.CLOSED) {
                Integer state = color.get(dep);
                if (state == null) {
                    walk(dep, byId, gates, color, path, cyclic);
                } else if (state == 1) {
                    List<Long> forward = new ArrayList<>(path);
                    java.util.Collections.reverse(forward);
                    int at = forward.indexOf(dep);
                    if (at >= 0) {
                        cyclic.addAll(forward.subList(at, forward.size()));
                    }
                }
            }
        }
        path.pop();
        color.put(id, 2);
    }
}
