package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * JPA entity: one actor was named by one comment (WIKI4AI-213).
 *
 * <p>This row is the difference between a mention that exists as text and a mention that
 * is delivered. Before WIKI4AI-213 nothing recorded a mention at all: the inbox's
 * {@code mention} stream selected {@code handoff} comments whose payload names
 * {@code to_handle}, and only from items the actor already owns. A comment writing
 * {@code @dsh219-3082-manager} on an item assigned to somebody else was therefore
 * invisible to the actor it addressed — the author believed they had handed something
 * over, and the recipient's inbox said nothing.</p>
 *
 * <p>One row per (comment, actor) pair. The DB UNIQUE constraint
 * {@code uq_work_item_comment_mentions} (V35) makes a second row for the same pair
 * impossible; the write path deduplicates before inserting, so the constraint is the
 * backstop rather than the mechanism, and it is what lets the same comment mention the
 * same actor twice in its text without duplicating the delivery.</p>
 *
 * <p>{@code workItemId} is denormalised on purpose. The inbox assembles its page from
 * comments and needs the item title for each one; keeping the item id here means that
 * never depends on re-reading the comment chain, and a cascade delete of a work item
 * still cleans the row through the comment's own cascade.</p>
 *
 * <p>{@code handle} is stored even though {@code actorId} identifies the actor. Handles
 * are what an author wrote and what a reader recognises; if an actor is renamed, the row
 * still says what the text claimed. It is not used for authorisation — the id is.</p>
 *
 * <p>Timestamps use {@link LocalDateTime}, matching the {@code TIMESTAMP} column of V35:
 * with {@code spring.jpa.hibernate.ddl-auto=validate} the entity and the migration must
 * agree on the JDBC type or the backend fails at startup.</p>
 */
@Entity
@Table(name = "work_item_comment_mentions",
        uniqueConstraints = @UniqueConstraint(name = "uq_work_item_comment_mentions",
                columnNames = {"comment_id", "actor_id"}),
        indexes = {
                @Index(name = "idx_wic_mentions_actor_comment", columnList = "actor_id, comment_id"),
                @Index(name = "idx_wic_mentions_comment", columnList = "comment_id")
        })
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class WorkItemCommentMention {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The comment that named the actor (work_item_comments, ON DELETE CASCADE). */
    @Column(name = "comment_id", nullable = false, updatable = false)
    private Long commentId;

    /** The item the comment belongs to (work_items, ON DELETE CASCADE). */
    @Column(name = "work_item_id", nullable = false, updatable = false)
    private Long workItemId;

    /** The actor that was named and must be delivered to (actors, ON DELETE CASCADE). */
    @Column(name = "actor_id", nullable = false, updatable = false)
    private Long actorId;

    /**
     * The handle exactly as it appeared in the comment text. Informational; authorisation
     * and delivery read {@code actorId}.
     */
    @Column(name = "handle", nullable = false, length = 64, updatable = false)
    private String handle;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        WorkItemCommentMention that = (WorkItemCommentMention) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "WorkItemCommentMention{"
                + "id=" + id
                + ", commentId=" + commentId
                + ", workItemId=" + workItemId
                + ", actorId=" + actorId
                + ", handle='" + handle + '\''
                + '}';
    }
}
