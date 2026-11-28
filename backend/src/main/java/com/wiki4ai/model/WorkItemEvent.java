package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreRemove;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * JPA Entity representing one entry of the append-only audit trail of a work item
 * (WIKI4AI-145, migration V21).
 *
 * <h2>Append-only, and what that means in this class</h2>
 * An event is a fact that happened. Facts are not edited after the fact, so this
 * entity is written once and never changed:
 * <ul>
 *   <li>it has <b>no setters</b> — the only way to build one is
 *   {@link WorkItemEventBuilder}, and every field is fixed at construction;</li>
 *   <li>{@link #refuseUpdate()} and {@link #refuseRemove()} are JPA lifecycle
 *   guards: Hibernate calls them before it writes an UPDATE or issues a DELETE for
 *   this entity, from <i>any</i> path — a repository, an EntityManager, a cascade —
 *   and they throw. An attempt to modify or remove an event is therefore not a
 *   convention somebody might forget; it is a failure.</li>
 * </ul>
 * The only removal that still happens is the database's own
 * {@code ON DELETE CASCADE} from {@code work_items} (SPEC's DDL), which is DDL-level
 * and never passes through JPA.
 *
 * <h2>No {@code @Version}</h2>
 * Optimistic locking protects a value that several writers compete over. A row of
 * an append-only table has no such value: it is written once by exactly one
 * transaction and never written again. A version column here would be a column that
 * can never legally change.
 *
 * <h2>Plain ids, not associations</h2>
 * {@code workItemId} and {@code actorId} are plain {@link Long} columns, exactly
 * like the attribution columns of {@link WorkItem} and {@link Document}: the real
 * constraint lives in the database ({@code ON DELETE CASCADE} / {@code ON DELETE
 * SET NULL}), and the entity deliberately does not model it as a JPA relationship.
 * That is also what keeps the audit out of Hibernate's cascade graph — no JPA path
 * can remove an event as a side effect of touching an item.
 *
 * <h2>Time</h2>
 * {@link LocalDateTime}, mapped to the {@code TIMESTAMP} (no time zone) column of
 * V21 — SPEC rule 11b. {@code java.time.Instant} would map to
 * {@code TIMESTAMP WITH TIME ZONE}, the postgres profile runs with
 * {@code ddl-auto: validate}, and the backend on dev .219 would not start.
 */
@Entity
@Table(name = "work_item_events")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class WorkItemEvent {

    /** The item was created. No predecessor state: {@code fromStatus} is null. */
    public static final String EVENT_CREATED = "created";

    /** A legal state transition performed through an update. */
    public static final String EVENT_STATUS_CHANGED = "status_changed";

    /** The atomic claim succeeded: the item moved from 'ready' to 'claimed'. */
    public static final String EVENT_CLAIMED = "claimed";

    /** A transition that dropped a live claim triple (assignee, token, lease). */
    public static final String EVENT_CLAIM_RELEASED = "claim_released";

    /** The holder renewed its lease. {@code fromStatus} and {@code toStatus} are the same. */
    public static final String EVENT_LEASE_EXTENDED = "lease_extended";

    /**
     * WIKI4AI-214: the lease of the named actor is about to pass its TTL. Recorded by the
     * sweep, not by a request, and recorded <b>once per lease window</b>: a sweep that runs
     * every minute must not put the same warning in the same inbox sixty times.
     *
     * <p>The event exists because the alternative was observed in production on 2026-11-18:
     * a reaper took three items from agents that were still working on them, and the agents
     * learned about it an hour later, from another agent's comment. A lease that expires
     * silently is a claim the holder believes it still has.</p>
     *
     * <p>{@code actorId} is the current holder — the only actor this warning is about, and
     * the one who can still act on it by renewing.</p>
     */
    public static final String EVENT_LEASE_EXPIRING = "lease_expiring";

    /** The reaper released a lease whose TTL had passed. Automatic: no request caused it. */
    public static final String EVENT_LEASE_EXPIRED = "lease_expired";

    /** The heal sweep removed a claim triple that was sitting on a claim-free state. */
    public static final String EVENT_STALE_CLAIM_CLEARED = "stale_claim_cleared";

    /** The item was deleted. No successor state: {@code toStatus} is null. */
    public static final String EVENT_DELETED = "deleted";

    /**
     * WIKI4AI-230: the CI of a mirrored change reached a terminal state. Recorded only on
     * the transition into a terminal state, so a mirror that repeats {@code success} does
     * not produce a queue of identical events.
     */
    public static final String EVENT_CI_FINISHED = "ci_finished";

    /**
     * WIKI4AI-230: a change was registered for the first time, so a review is now owed on
     * it. Recorded on creation only — re-registering the same natural key is not a new
     * request for review.
     */
    public static final String EVENT_REVIEW_REQUESTED = "review_requested";

    /**
     * WIKI4AI-230 part 5b: a review verdict turned one change mergeable — its CI is
     * green, nothing conflicts, its dependencies are met and a verdict cleared it.
     *
     * <p>The constant did not exist while a verdict could not name the change it judges
     * ({@code change_id} on the review contract): a gate that guessed that link would
     * tell an agent a change may merge when nothing approved it. It is recorded only on
     * the flip from not-ready to ready, so a re-review does not refill the inbox with
     * the same fact.
     */
    public static final String EVENT_READY_TO_MERGE = "ready_to_merge";

    /**
     * WIKI4AI-220: this item's declared touches overlap with another item the
     * project is actively working on (claimed or running). Recorded on both items,
     * each addressed to its holder, so both holders see the same fact in their
     * events stream — the card's acceptance is that neither learns about a shared
     * file only when the merge conflicts.
     */
    public static final String EVENT_OVERLAP = "overlap";

    /**
     * WIKI4AI-237 §3: a field of the item was edited — title, body, priority, labels,
     * touches, external reference or parent. Recorded for every edit that actually
     * changed a value, with the acting actor in {@code actor_id} and the changed field
     * names, the short scalar before/after pairs and the caller's reason in the payload.
     *
     * <p>This kind supersedes the sentence "an update that changes only the title, the
     * body or the labels records nothing" that WIKI4AI-145 wrote into this table's
     * vocabulary. 145 was right about what the table is — a timeline, not a changelog of
     * prose — and wrong about what the card needs: a human editing the stack must be
     * traceable ("kto, kedy, čo, prečo") even when no state moved. The distinction that
     * survives is in the payload: a state change carries {@code from_status}/{@code
     * to_status}, an edit carries field names and holds no status pair.
     *
     * <p>An edit that sends a field its item already holds changes nothing and records
     * nothing: the audit answers what became different, not what was sent.
     */
    public static final String EVENT_FIELDS_CHANGED = "fields_changed";

    /**
     * WIKI4AI-237 §4: somebody with stack-management rights tried to retire an item that
     * an agent is holding. The retirement itself was refused — 409
     * {@code CANCEL_REQUIRES_RELEASE} — and this row is the card's guarantee that the
     * refusal is not silent: the holder is named in {@code actor_id} and reads the attempt
     * in its events stream, with the reason the retirement was asked for.
     *
     * <p>It is the only event row in this table that describes a change that did not
     * happen, and it is written in its own transaction for exactly that reason: the
     * request's transaction is rolled back by the 409, so a row written inside it would
     * disappear with it. See {@code WorkItemCancelNoticeService}.
     */
    public static final String EVENT_CANCEL_REQUESTED = "cancel_requested";

    /**
     * WIKI4AI-237 follow-up: the external-tracker binding of the item was released
     * through {@code PUT /work-items/{id}} with {@code clearExternalRef=true}.
     * Recorded only when a binding actually existed — an unbind of an unbound item
     * changed nothing, and this table records facts, not requests. The reference
     * that was cut lives in the payload ({@code released_ref}): "which link was
     * removed" is the whole point of the row, and it is what lets a wrong unbind
     * be undone by re-binding the very same ref.
     */
    public static final String EVENT_EXTERNAL_UNBOUND = "external_unbound";

    /**
     * WIKI4AI-268: a native {@code dependsOn} edge was removed through
     * {@code DELETE /api/v1/work-items/{id}/dependencies/{dependsOnId}}.
     *
     * <p>WIKI4AI-236 built the gate as a read and never wrote an event when an edge
     * was added or removed — the timeline could not answer "who opened this gate, and
     * who closed it again". The deadlock incident behind this card (a slice depending
     * on its own epic, the epic waiting on its slices) was debugged from the item
     * bodies alone because the edge's whole life was invisible. This row is the
     * removal half of that record: the edge is named in the payload
     * ({@code depends_on_item_id}, plus its title when the target still exists), the
     * acting actor in {@code actor_id}, and neither status column is set — removing a
     * dependency moves no state.</p>
     *
     * <p>Recorded only when an edge actually existed: an idempotent no-op would pad
     * the timeline with rows describing nothing, the same rule {@code external_unbound}
     * follows. (The endpoint answers 404 for a missing edge, so today a no-op never
     * reaches the write at all; the rule is stated because it is the rule, not because
     * the path can currently reach it.)</p>
     */
    public static final String EVENT_DEPENDENCY_REMOVED = "dependency_removed";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * The work item this event belongs to (V20). Plain id, not an association —
     * see the class comment. NOT NULL: an event that belongs to no item is not a
     * fact about anything.
     */
    @Column(name = "work_item_id", nullable = false)
    private Long workItemId;

    /**
     * The actor the event is attributed to (V15 registry), or null. Nullable by
     * design: the lease reaper runs on a timer and carries no credential, so for
     * its events there is no caller to name — what is named instead is the actor
     * whose lease or claim was lost. Never taken from a request body, a query
     * parameter or a header.
     */
    @Column(name = "actor_id")
    private Long actorId;

    /** One of the {@code EVENT_*} constants of this class. */
    @Column(name = "event", nullable = false, length = 32)
    private String event;

    /** State before, or null when the event has no predecessor ('created', backfilled rows). */
    @Column(name = "from_status", length = 16)
    private String fromStatus;

    /** State after, or null when the event has no successor ('deleted'). */
    @Column(name = "to_status", length = 16)
    private String toStatus;

    /**
     * Optional JSON detail. TEXT, like {@code work_items.body}. Carries facts
     * (which lease expired, which assignee was cleared) and never a claim token:
     * the token is the secret that authorises work on an item.
     */
    @Column(name = "payload", columnDefinition = "TEXT")
    private String payload;

    /** When it happened. {@code updatable = false} states the same rule the guards enforce. */
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /**
     * JPA lifecycle guard: an UPDATE of an event row is refused.
     * <p>
     * Throwing here is deliberate. A silent no-op would let a caller believe its
     * write succeeded; an exception names the operation that is not allowed, and
     * the transaction that attempted it is rolled back, so no half-written audit
     * survives.
     */
    @PreUpdate
    protected void refuseUpdate() {
        throw new IllegalStateException(
                "work_item_events is append-only: event " + id + " ('" + event
                        + "') cannot be updated");
    }

    /**
     * JPA lifecycle guard: a DELETE of an event row through JPA is refused.
     * <p>
     * The database's own {@code ON DELETE CASCADE} from {@code work_items} is not
     * affected — it is DDL-level and never reaches this callback.
     */
    @PreRemove
    protected void refuseRemove() {
        throw new IllegalStateException(
                "work_item_events is append-only: event " + id + " ('" + event
                        + "') cannot be deleted");
    }

    @PrePersist
    protected void onCreate() {
        // Set only when it was not supplied: the backfill of V21 and any future
        // importer need to state the moment the fact happened, not the moment the
        // row was inserted. Everything the application records leaves this null and
        // gets "now".
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        WorkItemEvent that = (WorkItemEvent) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "WorkItemEvent{" +
                "id=" + id +
                ", workItemId=" + workItemId +
                ", actorId=" + actorId +
                ", event='" + event + '\'' +
                ", fromStatus='" + fromStatus + '\'' +
                ", toStatus='" + toStatus + '\'' +
                ", createdAt=" + createdAt +
                '}';
    }
}
