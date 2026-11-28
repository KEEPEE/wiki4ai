package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Objects;

/**
 * JPA entity of one actor's recurring availability schedule (WIKI4AI-251 MR2,
 * migration V45).
 *
 * <h2>Why an actor has a schedule at all</h2>
 * WIKI4AI-251 MR1 answered "when is this <em>resource</em> meant to be up". The planning
 * half of MR2 asks the same question of an <em>agent</em>: a claim that starts twelve
 * minutes before the agent's own window ends is a claim whose lease (45 min) will
 * outlive the agent, and the reaper will take the work back. The gate and the
 * {@code window_closing} inbox item both need one fact — when does this actor's window
 * close — and that fact is this row. It is structurally identical to
 * {@code resource_availability} (V43) on purpose: one calculator answers both questions,
 * and a second shape would mean a second arithmetic to test.
 *
 * <h2>This is not presence</h2>
 * {@code Actor.lastSeenAt} / {@code presenceStatus} (V17, WIKI4AI-224) measure whether
 * the agent is answering <em>now</em>. This row is a <b>statement of intent</b>: the
 * hours the agent is scheduled to work. An agent can be present outside its window and
 * absent inside it, and both readings are correct at once. Neither field is derived
 * from the other, and neither may be used to answer the other's question.
 *
 * <h2>One row per actor</h2>
 * {@code actor_id} is UNIQUE (V45, mirrored here). Two schedules for one actor would
 * make "when does my window close" unanswerable. The FK is {@code ON DELETE CASCADE}:
 * a schedule outlives nothing.
 *
 * <h2>Time columns and the missing CHECK</h2>
 * {@link LocalTime} for {@code fromTime}/{@code toTime} — a TIME column, the wall clock
 * of the actor's zone, exactly like V43 and {@code calendar_events.start_time} (V13).
 * No CHECK that {@code from_time < to_time}: a window whose close is before its open
 * crosses midnight (a night-shift agent), and a database constraint cannot tell that
 * from a typo. The service rejects only {@code from == to}.
 */
@Entity
@Table(name = "actor_availability",
        uniqueConstraints = @UniqueConstraint(name = "uq_actor_availability_actor",
                columnNames = "actor_id"))
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
@Check(name = "chk_actor_availability_days", constraints = "length(days) > 0")
public class ActorAvailability {

    /** Zone used when the caller does not name one — explicit, never the server's default. */
    public static final String DEFAULT_TZ = "UTC";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Owning actor. {@code ON DELETE CASCADE} in V45. */
    @Column(name = "actor_id", nullable = false, unique = true)
    private Long actorId;

    /**
     * Weekday specification as written: {@code Mon-Fri}, {@code Mon,Wed,Fri}. Validated
     * and normalised by the service; stored verbatim so a GET answers with what the
     * caller said.
     */
    @Column(name = "days", nullable = false, length = 64)
    private String days;

    /** Wall-clock open of the window. May be after {@code toTime} — that crosses midnight. */
    @Column(name = "from_time", nullable = false)
    private LocalTime fromTime;

    /** Wall-clock close of the window, exclusive. */
    @Column(name = "to_time", nullable = false)
    private LocalTime toTime;

    /** IANA zone id the window is read in ({@code ZoneId.of} validated by the service). */
    @Column(name = "tz", nullable = false, length = 64)
    private String tz;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    // ── Setters (service layer only) ──────────────────────────────────────────
    // Deliberately absent: setId, setActorId, setCreatedAt.

    public void setDays(String days) {
        this.days = days;
    }

    public void setFromTime(LocalTime fromTime) {
        this.fromTime = fromTime;
    }

    public void setToTime(LocalTime toTime) {
        this.toTime = toTime;
    }

    public void setTz(String tz) {
        this.tz = tz;
    }

    /** Zone id of this schedule. Never null: the column is NOT NULL with a default. */
    public String zoneId() {
        return tz == null || tz.isBlank() ? DEFAULT_TZ : tz;
    }

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        createdAt = now;
        updatedAt = now;
        if (tz == null || tz.isBlank()) {
            this.tz = DEFAULT_TZ;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ActorAvailability that = (ActorAvailability) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "ActorAvailability{"
                + "id=" + id
                + ", actorId=" + actorId
                + ", days='" + days + '\''
                + ", fromTime=" + fromTime
                + ", toTime=" + toTime
                + ", tz='" + tz + '\''
                + '}';
    }
}
