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
 * JPA entity of one temporary exception to a resource's schedule (WIKI4AI-251 MR1,
 * migration V43).
 *
 * <h2>An override is a window, and it expires by itself</h2>
 * {@code fromAt}..{@code toAt} is an absolute span, not a recurring one, and there is no
 * reaper and no flag that ends it: an override stops applying the moment
 * {@code now >= toAt}. That is what "dočasné okno s expiráciou" means in the card, and it
 * is why the row needs no state machine — expiry is a comparison, not an event somebody
 * has to remember to fire. The row stays in the table as history, exactly like a released
 * reservation does.
 *
 * <h2>{@code mode} is the direction; {@code state} is whether the row is still open</h2>
 * The two are different facts and the entity keeps them apart:
 * <ul>
 *   <li>{@code mode} — {@code on} makes the resource available for the span even if the
 *       schedule says off (the card's "dnes do 23:00"); {@code off} takes it away even if
 *       the schedule says on (a maintenance window). Both are needed for an exception to
 *       be an exception: a schedule that can only be widened cannot express "off for
 *       maintenance". This is the value the schedule computation reads, and the value the
 *       REST body, the MCP tool, the CLI and the clients all call {@code mode}.</li>
 *   <li>{@code state} — {@code open} while the exception is a live row, {@code closed}
 *       once somebody closes it out. It says nothing about availability. MR1 has no
 *       operation that closes a row — expiry is the comparison with {@code toAt} — so
 *       every row MR1 writes is {@code open} and the column is only the activity marker
 *       a later story would move.</li>
 * </ul>
 *
 * <h2>Overlap</h2>
 * Nothing forbids two overrides covering the same instant, and merging their effects
 * would be a guess. The rule is in {@code ResourceScheduleCalculator}: the override
 * created last wins. It is deterministic, it is what "the operator just changed it"
 * means, and it is asserted by a test.
 *
 * <h2>Time columns</h2>
 * {@link LocalDateTime} on TIMESTAMP (no time zone), and the value stored is <b>UTC</b> —
 * the same convention as every other time this schema holds (WIKI4AI-221). An override
 * is an instant, so unlike the recurring window it is not read in the resource's zone;
 * the service converts whatever offset the caller sent into UTC before it writes.
 */
@Entity
@Table(name = "resource_overrides")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
@Check(name = "chk_resource_override_window", constraints = "to_at > from_at")
@Check(name = "chk_resource_override_mode", constraints = "mode IN ('on', 'off')")
@Check(name = "chk_resource_override_state", constraints = "state IN ('open', 'closed')")
public class ResourceOverride {

    /** The override makes the resource available for its span. */
    public static final String MODE_ON = "on";

    /** The override makes the resource unavailable for its span. */
    public static final String MODE_OFF = "off";

    /** The exception row is still a live one. Activity, not direction. */
    public static final String STATE_OPEN = "open";

    /** The exception row has been closed out. MR1 never writes this value. */
    public static final String STATE_CLOSED = "closed";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Owning resource. {@code ON DELETE CASCADE} in V43. */
    @Column(name = "resource_id", nullable = false)
    private Long resourceId;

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

    /** Free-text reason — "dnes do 23:00", "maintenance". Carried into every read. */
    @Column(name = "note", length = 255)
    private String note;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    // ── Setters (service layer only) ──────────────────────────────────────────
    // Deliberately absent: setId, setResourceId, setCreatedAt, and no setter for the
    // window either. An override is written once and then only read; changing its span
    // in place would rewrite history that another actor may already have planned around.

    /** True while {@code moment} is inside this window (start inclusive, end exclusive). */
    public boolean covers(LocalDateTime moment) {
        return !moment.isBefore(fromAt) && moment.isBefore(toAt);
    }

    /** True when this window can still apply to anything at or after {@code moment}. */
    public boolean notExpiredAt(LocalDateTime moment) {
        return toAt.isAfter(moment);
    }

    /**
     * True when this exception turns the resource on for its span. The derivation reads
     * {@code mode}, never {@code state}: an open row whose mode is {@code off} is an
     * open instruction to keep the resource down.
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
        ResourceOverride that = (ResourceOverride) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "ResourceOverride{"
                + "id=" + id
                + ", resourceId=" + resourceId
                + ", fromAt=" + fromAt
                + ", toAt=" + toAt
                + ", mode='" + mode + '\''
                + ", state='" + state + '\''
                + ", note='" + note + '\''
                + '}';
    }
}
