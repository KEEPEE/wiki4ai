package com.wiki4ai.repository;

import com.wiki4ai.model.ResourceAction;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Repository interface for the {@link ResourceAction} entity (WIKI4AI-251 MR2).
 * <p>
 * No atomic statement here: an action row is read whole and written whole, and the thing
 * that must not be duplicated is the pair (resource, direction) — which is a UNIQUE
 * constraint in V45, not a check-then-insert in the service. Two concurrent PUTs that
 * both inserted would leave a resource with two instructions for 21:30 and no rule for
 * which one an adapter should run.
 * <p>
 * {@link #findAllByOrderByResourceIdAscDirectionAsc()} exists for
 * {@code GET /api/v1/resources/due-actions}, which walks every declared action once per
 * poll. The table holds at most two rows per resource, so a full scan is the honest
 * shape of that query; ordering by resource keeps the grouping in the service free of a
 * sort.
 */
@Repository
public interface ResourceActionRepository extends JpaRepository<ResourceAction, Long> {

    /** Both edges of one resource, ordered so a response reads start-then-stop. */
    List<ResourceAction> findByResourceIdOrderByDirectionAsc(Long resourceId);

    /** One edge of one resource — the row a PUT replaces. */
    Optional<ResourceAction> findByResourceIdAndDirection(Long resourceId, String direction);

    /** Every declared action, for the due-actions sweep. */
    List<ResourceAction> findAllByOrderByResourceIdAscDirectionAsc();
}
