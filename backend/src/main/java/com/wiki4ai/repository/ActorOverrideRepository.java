package com.wiki4ai.repository;

import com.wiki4ai.model.ActorOverride;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Repository interface for the {@link ActorOverride} entity (WIKI4AI-251 MR2).
 * <p>
 * Same shape as {@code ResourceOverrideRepository}: the one query that matters is
 * {@link #findByActorIdAndToAtAfterOrderByFromAtAsc}, because the schedule computation
 * walks the future and an override whose {@code toAt} is in the past can affect no
 * future instant at all. The pair (actor_id, to_at) is exactly the index of V45.
 * <p>
 * Ordering by {@code fromAt} is the input order; the tie-break that decides overlapping
 * overrides is by {@code id} and lives in {@code ResourceScheduleCalculator}, where the
 * rule is stated once and tested for both subjects.
 */
@Repository
public interface ActorOverrideRepository extends JpaRepository<ActorOverride, Long> {

    /** Overrides of one actor that can still apply at or after {@code moment}. */
    List<ActorOverride> findByActorIdAndToAtAfterOrderByFromAtAsc(Long actorId,
                                                                 LocalDateTime moment);

    /** Every override of one actor, newest first — the history view. */
    List<ActorOverride> findByActorIdOrderByCreatedAtDesc(Long actorId);
}
