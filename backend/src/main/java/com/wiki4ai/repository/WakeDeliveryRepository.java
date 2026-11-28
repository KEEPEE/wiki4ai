package com.wiki4ai.repository;

import com.wiki4ai.model.WakeDelivery;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.CrudRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Data access for the wake delivery log (WIKI4AI-218).
 *
 * <p>{@link CrudRepository} rather than {@code JpaRepository}: this table is
 * append-only and nobody paginates it by {@code Page} for writes. The read that
 * matters is the one the coalescing decision makes — the newest accepted wake of an
 * actor — and V33 indexes {@code (actor_id, created_at DESC)} for it.
 */
@Repository
public interface WakeDeliveryRepository extends CrudRepository<WakeDelivery, Long> {

    /**
     * The newest wake that actually reached the actor, used by the coalescing rule.
     * Rows marked {@code coalesced} or {@code skipped} are deliberately excluded:
     * they record that nothing was sent, so they must not restart the window.
     */
    List<WakeDelivery> findTop1ByActorIdAndOutcomeInOrderByCreatedAtDesc(
            Long actorId, List<String> outcomes);

    /** The log as an operator reads it: newest first. */
    Page<WakeDelivery> findByActorIdOrderByIdDesc(Long actorId, Pageable pageable);

    /** For tests and for the "did the window fold my five comments into one" question. */
    List<WakeDelivery> findByActorIdAndCreatedAtAfterOrderByIdAsc(Long actorId, LocalDateTime since);

    /**
     * WIKI4AI-225 MR2: the row written under an idempotency key, if any. This is the
     * cross-run half of "two runs, one effect": the key lives in the log, not in a
     * process-local map, so a second process finds the first process's row.
     */
    Optional<WakeDelivery> findByIdempotencyKey(String idempotencyKey);

    /**
     * WIKI4AI-225 MR2: the newest attempt of THIS message for this actor, used by the
     * coalescing rule. Like the window rule above, rows that record that nothing was
     * sent ({@code coalesced}, {@code skipped}) must not restart the window.
     */
    List<WakeDelivery> findTop1ByActorIdAndMessageSha256AndOutcomeInOrderByCreatedAtDesc(
            Long actorId, String messageSha256, List<String> outcomes);
}
