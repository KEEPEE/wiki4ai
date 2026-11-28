package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;

import java.time.LocalDateTime;

/**
 * A native dependency between two work items (WIKI4AI-236, migration V34):
 * {@code workItemId} may not enter {@code ready} nor be claimed while
 * {@code dependsOnItemId} is neither {@code done} nor {@code cancelled}.
 * <p>
 * This is the native counterpart of the {@code after:<ref>} label of WIKI4AI-244.
 * The label stays valid and untouched (D-85); the pair is what the ready/claim
 * gate enforces, because a label was only ever read by the queue scan.
 * <p>
 * Time columns are {@link LocalDateTime} (SPEC rule 11b), like every other entity.
 */
@Entity
@Table(name = "work_item_dependencies",
        uniqueConstraints = @UniqueConstraint(name = "uq_work_item_dependencies",
                columnNames = {"work_item_id", "depends_on_item_id"}))
@Check(name = "chk_work_item_dependency_not_self",
        constraints = "work_item_id <> depends_on_item_id")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class WorkItemDependency {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The item that waits. */
    @Column(name = "work_item_id", nullable = false)
    private Long workItemId;

    /** The item it waits for. */
    @Column(name = "depends_on_item_id", nullable = false)
    private Long dependsOnItemId;

    @Column(name = "created_by_actor_id")
    private Long createdByActorId;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void prePersist() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
