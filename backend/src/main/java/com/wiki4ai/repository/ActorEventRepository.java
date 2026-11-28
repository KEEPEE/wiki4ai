package com.wiki4ai.repository;

import com.wiki4ai.model.ActorEvent;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;

/**
 * Data access for agent health reports (WIKI4AI-232). Derived queries only — no
 * {@code RETURNING}, no {@code ON CONFLICT} — so they stay portable to the H2 test
 * database, as in {@code ActorRepository}.
 */
@Repository
public interface ActorEventRepository extends JpaRepository<ActorEvent, Long> {

    /** The log as an operator or an adapter reads it: newest first. */
    Page<ActorEvent> findByActorIdOrderByIdDesc(Long actorId, Pageable pageable);

    /**
     * How many reports of one type an actor made after a moment — the count a rule
     * needs. It is a count over an indexed (actor_id, created_at) range rather than a
     * scan, which is why {@code context_pct} and {@code event_type} are columns.
     */
    int countByActorIdAndEventTypeAndCreatedAtAfter(
            Long actorId, String eventType, LocalDateTime after);
}
