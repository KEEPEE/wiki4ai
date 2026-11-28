package com.wiki4ai.repository;

import com.wiki4ai.model.WorkItemChange;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Repository interface for the {@link WorkItemChange} entity (WIKI4AI-230, V30).
 *
 * <h2>Reads, in the order the card asks for them</h2>
 * The acceptance sentence is "2 MR, CI zelené, review OK → pripravené na merge v poradí
 * !6 → !7". Every read here exists to answer a piece of that sentence:
 * <ul>
 *   <li>{@link #findByWorkItemIdOrderByIdAsc} — the change list of one work item;</li>
 *   <li>{@link #findStackRoots} — the changes nothing else waits for, i.e. the head of
 *       the merge order;</li>
 *   <li>{@link #countByWorkItemId} — the "2 MR" count;</li>
 *   <li>{@link #findByProviderAndProjectRef} — the adapter's view when it polls one
 *       project and refreshes every change of that project in one pass;</li>
 *   <li>{@link #findByDependsOnChangeId} — who is waiting for this change, which is what
 *       makes "ready to merge" a fact about the stack and not about one row.</li>
 * </ul>
 *
 * <h2>No write methods here</h2>
 * The mirrored columns are updated through the entity ({@code mirrorState}) inside the
 * adapter's transaction, and the natural-key upsert is a lookup plus a save. A
 * {@code @Modifying} query would let a caller change the state of a change without the
 * adapter having seen the provider, which is exactly the fiction this table exists to
 * prevent.
 *
 * <h2>Ordering is by id, not by iid</h2>
 * {@code iid} is the provider's number and is unique per project, not across projects:
 * ordering a work item's changes by {@code iid} would interleave two providers. The
 * merge order is expressed by {@code dependsOnChangeId}; {@code id} ordering only makes
 * the list stable so that two reads of the same state look identical.
 */
@Repository
public interface WorkItemChangeRepository extends JpaRepository<WorkItemChange, Long> {

    /** Every change of one work item, in a stable order (the {@code changes[]} view). */
    List<WorkItemChange> findByWorkItemIdOrderByIdAsc(Long workItemId);

    /** The adapter's upsert lookup on the natural key of V30. */
    Optional<WorkItemChange> findByProviderAndProjectRefAndIid(
            @Param("provider") String provider,
            @Param("projectRef") String projectRef,
            @Param("iid") Long iid);

    /** How many changes a work item has — the "2 MR" of the acceptance sentence. */
    long countByWorkItemId(Long workItemId);

    /** All changes this system knows about in one provider project (the poll view). */
    List<WorkItemChange> findByProviderAndProjectRef(String provider, String projectRef);

    /** The changes of a work item that nothing depends on — the head of the merge order. */
    List<WorkItemChange> findByWorkItemIdAndDependsOnChangeIdIsNullOrderByIdAsc(Long workItemId);

    /** The changes waiting for this one. Empty means nothing downstream is blocked. */
    List<WorkItemChange> findByDependsOnChangeId(Long dependsOnChangeId);

    /**
     * The changes in one state whose work item is one of {@code workItemIds} — the
     * "merged MR" count of the throughput read (WIKI4AI-247). The ids are passed as
     * values (the caller resolves project membership), the same whole-value {@code IN}
     * shape every other filtered read in this layer uses.
     */
    List<WorkItemChange> findByWorkItemIdInAndState(Collection<Long> workItemIds, String state);
}
