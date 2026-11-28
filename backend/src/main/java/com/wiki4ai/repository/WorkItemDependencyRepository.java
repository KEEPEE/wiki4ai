package com.wiki4ai.repository;

import com.wiki4ai.model.WorkItemDependency;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Repository for native work-item dependencies (WIKI4AI-236). The two directions
 * are separate reads on purpose: the gate asks "what does this item wait for"
 * ({@link #findByWorkItemId}), cycle detection walks the same edges from the
 * other end, and "who waits for me" ({@link #findByDependsOnItemId}) is what a
 * blocker listing names back to the caller.
 */
@Repository
public interface WorkItemDependencyRepository extends JpaRepository<WorkItemDependency, Long> {

    List<WorkItemDependency> findByWorkItemId(Long workItemId);

    List<WorkItemDependency> findByDependsOnItemId(Long dependsOnItemId);

    Optional<WorkItemDependency> findByWorkItemIdAndDependsOnItemId(Long workItemId, Long dependsOnItemId);
}
