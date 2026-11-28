package com.wiki4ai.service;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The answer to "which of these changes can merge, and in what order"
 * (WIKI4AI-230, part 4b).
 * <p>
 * Two lists, because they are two different questions and collapsing them is how
 * a reviewer gets told to merge something that cannot merge:
 * <ul>
 *   <li>{@code order} — every change that <b>can</b> merge, dependencies first.
 *       This is the "poradie !6 → !7" from the acceptance test.</li>
 *   <li>{@code mergeableNow} — the subset whose dependency is <b>already
 *       merged</b>. Merging in that order is what unblocks the rest.</li>
 * </ul>
 * {@code gates} carries one code per change, including the changes that are not
 * ready, so the caller can say why instead of saying "no".
 */
public record MergePlan(
        List<Long> order,
        List<Long> mergeableNow,
        Map<Long, MergeGate> gates,
        /** Open changes whose base is behind the target branch. Reported, not blocking — see the calculator. */
        List<Long> staleBase,
        /** Change ids caught in a dependency cycle. */
        List<Long> cycle) {

    public MergePlan {
        order = List.copyOf(order);
        mergeableNow = List.copyOf(mergeableNow);
        gates = Map.copyOf(new LinkedHashMap<>(gates));
        staleBase = List.copyOf(staleBase);
        cycle = List.copyOf(cycle);
    }

    public MergeGate gateOf(Long changeId) {
        return gates.getOrDefault(changeId, MergeGate.DEPENDENCY_UNMET);
    }

    public boolean isReady(Long changeId) {
        return gates.get(changeId) == MergeGate.READY;
    }

    public Set<Long> blocked() {
        Set<Long> out = new LinkedHashSet<>(gates.keySet());
        out.removeAll(order);
        return out;
    }

    public boolean isFullyReady() {
        return blocked().isEmpty();
    }
}
