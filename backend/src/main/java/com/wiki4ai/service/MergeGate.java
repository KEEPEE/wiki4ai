package com.wiki4ai.service;

/**
 * Why a change is or is not ready to merge (WIKI4AI-230, part 4b).
 * <p>
 * One code per cause, because the answer is shown to an agent that then acts on
 * it: "blocked" without a cause makes the agent ask the director, which is the
 * manual round-trip this card exists to remove.
 */
public enum MergeGate {

    /** Green CI, no conflicts, review cleared, dependency already merged or merged earlier in this plan. */
    READY,
    /** Merged already — not a blocker, and it satisfies anything that depends on it. */
    MERGED,
    /** Closed without merging — it will never satisfy a dependent change. */
    CLOSED,
    /** The merge would conflict. */
    CONFLICTS,
    /** CI ran and failed. */
    CI_FAILED,
    /** CI is still running. */
    CI_PENDING,
    /** CI status is unknown — treated as not green, on purpose. */
    CI_UNKNOWN,
    /** A reviewer filed a blocker. */
    REVIEW_BLOCKER,
    /** Nobody has reviewed it yet. */
    REVIEW_PENDING,
    /** Its dependency is not merged and is not itself ready. */
    DEPENDENCY_UNMET,
    /** The dependency chain contains a cycle, so nothing in it can ever be first. */
    CYCLE,
    /**
     * The project demands an up-to-date base (D-99) and this change's base is behind
     * the target branch. Only reachable when the project opted in: the default policy
     * reports a stale base and does not block.
     */
    STALE_BASE_REQUIRED
}
