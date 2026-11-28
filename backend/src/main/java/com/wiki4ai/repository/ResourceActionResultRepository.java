package com.wiki4ai.repository;

import com.wiki4ai.model.ResourceActionResult;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Repository interface for the {@link ResourceActionResult} entity (WIKI4AI-251 part E).
 * <p>
 * One read pattern, one method. A report is inserted once and never updated — the entity
 * has no setters for the same reason — so there is no finder by id, no update, and no
 * atomic statement: nothing here races. Two adapters reporting the same boundary both
 * append, and the log keeps both, because "the second one said it had already done it"
 * is information rather than a conflict.
 * <p>
 * {@link #findByResourceIdOrderByCreatedAtDescIdDesc} takes a {@link Pageable} rather
 * than a {@code findTopN} derived name because the limit is a caller-supplied number:
 * a derived {@code findTop<N>} would need one method per limit, and an unbounded
 * "give me every report of this resource" is the one query this table must never run —
 * it is the table that grows by one row per boundary per resource per day.
 */
@Repository
public interface ResourceActionResultRepository extends JpaRepository<ResourceActionResult, Long> {

    /** The newest reports of one resource, newest first; {@code id} breaks a created_at tie. */
    List<ResourceActionResult> findByResourceIdOrderByCreatedAtDescIdDesc(Long resourceId,
                                                                          Pageable pageable);
}
