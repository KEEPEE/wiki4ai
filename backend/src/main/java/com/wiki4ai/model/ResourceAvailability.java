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
 * JPA entity of one resource's recurring availability schedule (WIKI4AI-251 MR1,
 * migration V43).
 *
 * <h2>What this table is, and what it is not</h2>
 * It says WHEN a resource is meant to be up: a set of weekdays plus a window of the day,
 * read in a named time zone. It is a <b>statement of intent</b>, not a measurement. MR1
 * computes with it and nothing else — no host is switched, no probe is run. That is why
 * the derived state of a resource outside its window is called {@code scheduled_off}
 * and never {@code offline}: "planned down" and "actually down" are different facts and
 * only the first one is known here (the adapter that could know the second is MR2).
 *
 * <h2>One row per resource</h2>
 * {@code resource_id} is UNIQUE (V43, mirrored here). A resource either has a schedule
 * or has none; two schedules for one resource would make "is it up now" unanswerable.
 * The FK is {@code ON DELETE CASCADE} — a schedule outlives nothing, and
 * {@code ResourceService.delete} removes the resource row, so the schedule must go with it.
 *
 * <h2>Time columns</h2>
 * {@link LocalTime} for {@code fromTime}/{@code toTime} — a {@code TIME} column, the wall
 * clock of the resource's zone, exactly like {@code calendar_events.start_time} of V13.
 * These are deliberately NOT instants: "opens at 07:00 in Europe/Bratislava" is what a
 * human means, and it stays 07:00 across a DST change. The instants are computed from
 * them by {@code ResourceScheduleCalculator} with {@code ZonedDateTime}, which is what
 * makes the summer/winter shift arithmetic correct instead of a fixed Duration.
 * {@code createdAt}/{@code updatedAt} are {@link LocalDateTime} on a TIMESTAMP column,
 * like every other entity here (SPEC rule 11b).
 *
 * <h2>No CHECK that from_time &lt; to_time</h2>
 * A window whose close is before its open crosses midnight — 22:00-06:00 is a night
 * shift, not a typo. A database constraint cannot tell those apart, so the rule lives in
 * the service, which rejects only {@code from == to} (neither a window nor a wrap).
 */
@Entity
@Table(name = "resource_availability",
        uniqueConstraints = @UniqueConstraint(name = "uq_resource_availability_resource",
                columnNames = "resource_id"))
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
@Check(name = "chk_resource_availability_days", constraints = "length(days) > 0")
public class ResourceAvailability {

    /** Zone used when the caller does not name one — explicit, never the server's default. */
    public static final String DEFAULT_TZ = "UTC";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Owning resource. {@code ON DELETE CASCADE} in V43. */
    @Column(name = "resource_id", nullable = false, unique = true)
    private Long resourceId;

    /**
     * Weekday specification as written: {@code Mon-Fri}, {@code Mon,Wed,Fri},
     * {@code Sat,Sun}. Validated and normalised by the service before it gets here;
     * stored verbatim so a GET answers with what the caller said, not with a
     * re-encoding of it.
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
    // Deliberately absent: setId, setResourceId, setCreatedAt. The row is created by
    // the service for a resource it just loaded; nothing else may repoint it.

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
        ResourceAvailability that = (ResourceAvailability) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "ResourceAvailability{"
                + "id=" + id
                + ", resourceId=" + resourceId
                + ", days='" + days + '\''
                + ", fromTime=" + fromTime
                + ", toTime=" + toTime
                + ", tz='" + tz + '\''
                + '}';
    }
}
