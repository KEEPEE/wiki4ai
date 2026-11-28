package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.Check;

import java.time.LocalDateTime;
import java.util.Set;

/**
 * JPA entity of one health report from an agent's harness (WIKI4AI-232, migration V41).
 *
 * <p>Before this story the only witness of a dying session was the harness's own log
 * file, which a watchdog had to read out of the container. A context overflow that
 * kills a relation after three failed compactions is visible there minutes before it
 * happens — and invisible to everything else. The adapter posts what it already knows;
 * this row is what the platform can act on.
 *
 * <p>{@code eventType} IS a CHECK constraint, unlike {@code adapter_type} (V33) or
 * {@code harness_type} (V39): those are open vocabularies of foreign systems where a
 * new member is a new module, while every health type has a rule that must be written
 * before the value means anything. Mirrored as {@link Check} because the test profile
 * builds its schema from the entities — the arrangement V25 and V30 established.
 * {@code contextPct} is a column, not a jsonb payload: the only payload number anything
 * computes with, and "how many compactions failed this hour" over a blob is a text
 * search instead of an indexed lookup.
 */
@Entity
@Table(name = "actor_events")
@Check(name = "ck_actor_events_type", constraints =
        "event_type IN ('turn_error', 'context_usage', 'compaction_failed', "
                + "'subagent_failed', 'stuck')")
@Check(name = "ck_actor_events_context_pct", constraints =
        "context_pct IS NULL OR context_pct BETWEEN 0 AND 100")
@Builder
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class ActorEvent {

    /** A turn of the agent failed (tool error, exception, aborted response). */
    public static final String TYPE_TURN_ERROR = "turn_error";

    /** How full the agent's context window is, as {@code contextPct} 0..100. */
    public static final String TYPE_CONTEXT_USAGE = "context_usage";

    /** The harness tried to compact the conversation and failed. */
    public static final String TYPE_COMPACTION_FAILED = "compaction_failed";

    /** A subagent the agent spawned failed. */
    public static final String TYPE_SUBAGENT_FAILED = "subagent_failed";

    /** The agent is not progressing — no new turn, no tool call. */
    public static final String TYPE_STUCK = "stuck";

    /**
     * The closed vocabulary of V41. Two sources of truth for one list — the SQL CHECK
     * and this set — so a test reads the migration and proves they agree, the way
     * {@code ProjectActor.ALIASES} does for V31.
     */
    public static final Set<String> TYPES = Set.of(
            TYPE_TURN_ERROR, TYPE_CONTEXT_USAGE, TYPE_COMPACTION_FAILED,
            TYPE_SUBAGENT_FAILED, TYPE_STUCK);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Whose harness reported it. Never taken from the body — see the controller. */
    @Column(name = "actor_id", nullable = false)
    private Long actorId;

    /** One of {@link #TYPES}; the CHECK of V41 is what makes an unknown value loud. */
    @Column(name = "event_type", nullable = false, length = 32)
    private String eventType;

    /**
     * Percent of the context window in use, 0..100. Only {@code context_usage} must
     * carry it; a value that is not stated stays null rather than 0 — "not measured"
     * and "empty context" are different facts.
     */
    @Column(name = "context_pct")
    private Integer contextPct;

    /** Free-text what happened, for the reader. Never parsed. */
    @Column(name = "detail", length = 512)
    private String detail;

    /**
     * The harness session this report belongs to — the same reference the runtime
     * profile of V39 carries, so a run of reports groups by its session.
     */
    @Column(name = "session_ref", length = 128)
    private String sessionRef;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
