package com.wiki4ai.repository;

import com.wiki4ai.model.ResourceOverride;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Repository interface for the {@link ResourceOverride} entity (WIKI4AI-251 MR1).
 * <p>
 * The one query that matters is {@link #findByResourceIdAndToAtAfterOrderByFromAtAsc}:
 * the schedule computation walks the future, and an override whose {@code toAt} is in the
 * past can affect no future instant at all. Reading it anyway would grow the input of
 * every computation with rows that are pure history. The pair (resource_id, to_at) is
 * exactly the index of V43.
 * <p>
 * Ordering by {@code fromAt} is the input order; the tie-break that decides overlapping
 * overrides is by {@code createdAt}/{@code id} and lives in
 * {@code ResourceScheduleCalculator}, where the rule is stated once and tested.
 */
@Repository
public interface ResourceOverrideRepository extends JpaRepository<ResourceOverride, Long> {

    /** Overrides of one resource that can still apply at or after {@code moment}. */
    List<ResourceOverride> findByResourceIdAndToAtAfterOrderByFromAtAsc(Long resourceId,
                                                                       LocalDateTime moment);

    /** Every override of one resource, newest first — the history view. */
    List<ResourceOverride> findByResourceIdOrderByCreatedAtDesc(Long resourceId);
}
