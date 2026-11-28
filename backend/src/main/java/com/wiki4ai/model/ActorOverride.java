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
import org.hibernate.annotations.Check;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * JPA entity of one temporary exception to an actor's availability (WIKI4AI-251 MR2,
 * migration V45). The sibling of {@code ResourceOverride} (V43) with the same meaning of
 * every field, because the same calculator reads both.
 *
 * <h2>Two columns, two different questions — do not read one as the other</h2>
 * <ul>
 *   <li>{@code mode} — the <b>direction</b> of the exception. {@code on} makes the actor
 *       available for the window, {@code off} takes that availability away. This is what
 *       the schedule computation reads and what the REST body, the MCP tool, the CLI and
 *       the clients all call {@code mode}.</li>
 *   <li>{@code state} — whether the exception row is still an open one ({@code open}) or
 *       has been closed out ({@code closed}). It says nothing about availability. MR2 has
 *       no operation that closes a row: a window expires by comparison with
 *       {@code toAt}, with no reaper and no flag, so every row MR2 writes is
 *       {@code open}.</li>
 * </ul>
 *
 * <p>{@code mode} has no DEFAULT on purpose. The direction is the one thing a caller has
 * to state; a default would let "off, this agent is on holiday" be forgotten into "on".
 *
 * <h2>What an actor override is for</h2>
 * The recurring window says "this agent works Mon-Fri 08:00-16:00 in Europe/Bratislava".
 * The override says "not this Tuesday" ({@code off}) or "yes, this Saturday"
 * ({@code on}). Both feed the same two readers as the resource case: the claim gate
 * (409 {@code WINDOW_CLOSING} when the effective window ends inside the threshold) and
 * the {@code window_closing} inbox stream.
 */
@Entity
@Table(name = "actor_overrides")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
@Check(name = "chk_actor_override_window", constraints = "to_at > from_at")
@Check(name = "chk_actor_override_mode", constraints = "mode IN ('on', 'off')")
@Check(name = "chk_actor_override_state", constraints = "state IN ('open', 'closed')")
public class ActorOverride {

    /** The override makes the actor available for its span. */
    public static final String MODE_ON = "on";

    /** The override makes the actor unavailable for its span. */
    public static final String MODE_OFF = "off";

    /** The exception row is still a live one. Activity, not direction. */
    public static final String STATE_OPEN = "open";

    /** The exception row has been closed out. MR2 never writes this value. */
    public static final String STATE_CLOSED = "closed";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Owning actor. {@code ON DELETE CASCADE} in V45. */
    @Column(name = "actor_id", nullable = false)
    private Long actorId;

    /** Inclusive start, UTC. */
    @Column(name = "from_at", nullable = false)
    private LocalDateTime fromAt;

    /** Exclusive end, UTC. Also the expiry — later than this, the row applies to nothing. */
    @Column(name = "to_at", nullable = false)
    private LocalDateTime toAt;

    /** {@code on} (available for the span) or {@code off} (not available). DB CHECK. */
    @Column(name = "mode", nullable = false, length = 8)
    private String mode;

    /** {@code open} or {@code closed} — activity of the row, never its direction. */
    @Column(name = "state", nullable = false, length = 8)
    private String state;

    /** Free-text reason — "dovolenka", "nocna smena". Carried into every read. */
    @Column(name = "note", length = 255)
    private String note;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    // ── Setters (service layer only) ──────────────────────────────────────────
    // Deliberately absent: setId, setActorId, setCreatedAt, and no setter for the window.
    // An override is written once and then only read; rewriting its span in place would
    // rewrite history another actor may already have planned around.

    /** True while {@code moment} is inside this window (start inclusive, end exclusive). */
    public boolean covers(LocalDateTime moment) {
        return !moment.isBefore(fromAt) && moment.isBefore(toAt);
    }

    /** True when this window can still apply to anything at or after {@code moment}. */
    public boolean notExpiredAt(LocalDateTime moment) {
        return toAt.isAfter(moment);
    }

    /**
     * True when this exception turns the actor on for its span. The derivation reads
     * {@code mode}, never {@code state}.
     */
    public boolean isOn() {
        return MODE_ON.equals(mode);
    }

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        if (state == null || state.isBlank()) {
            this.state = STATE_OPEN;
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ActorOverride that = (ActorOverride) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "ActorOverride{"
                + "id=" + id
                + ", actorId=" + actorId
                + ", fromAt=" + fromAt
                + ", toAt=" + toAt
                + ", mode='" + mode + '\''
                + ", state='" + state + '\''
                + ", note='" + note + '\''
                + '}';
    }
}
