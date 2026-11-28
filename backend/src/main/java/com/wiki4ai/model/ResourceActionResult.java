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
 * JPA entity of one <b>report</b> from an adapter about one action it performed
 * (WIKI4AI-251 part E, migration V47).
 *
 * <h2>A log, not a declaration</h2>
 * {@link ResourceAction} (V45) is what wiki publishes: "at the open edge of this
 * window, do X". This row is the other half of the loop — what the adapter said back:
 * "I did X at that boundary, and it worked / failed / I refused / I had already done
 * it". Nothing in this repository reads this row and acts on it. Accepting a report
 * does not make wiki execute anything, and adding such a consumer would move the
 * execution boundary the whole feature exists to keep apart.
 *
 * <h2>Wiki still executes nothing — a report is not an instruction</h2>
 * The row is written by the adapter, which is the only component that knows what
 * happened on its host. That is also why writing one is not an admin operation: the
 * adapter holds an ordinary token, and a rule that required admin to report would
 * silence exactly the one party with the knowledge. Admin writes the declaration;
 * the host writes the outcome. Neither can do the other's job.
 *
 * <h2>{@code status} is a closed vocabulary with a CHECK</h2>
 * Every value has a written meaning: {@code ok} performed, {@code failed} attempted
 * and the attempt failed, {@code skipped_allowlist} the adapter refused because the
 * command is not in <b>its own</b> allowlist on that host — a security decision of
 * the host, not a defect — {@code skipped_duplicate} the boundary was already handled
 * (the adapter polls every five minutes, the due-actions window is ±2 minutes, so one
 * boundary is legitimately seen twice). A fifth status without a rule is a row nobody
 * can act on, which is what the CHECK prevents.
 *
 * <h2>No unique key on (resource, direction, boundary)</h2>
 * Deliberate. Two rows for one boundary — the first {@code ok}, the second
 * {@code skipped_duplicate} — are the evidence that the adapter's dedup works. A
 * unique key would turn that evidence into a constraint violation the adapter would
 * have to suppress, and a log that hides its own duplicates proves nothing.
 *
 * <h2>Time columns</h2>
 * {@code boundaryAt} is the boundary the adapter read from due-actions ({@code at} in
 * the API), stored naive in UTC the way {@code ResourceScheduleCalculator.toUtcLocal}
 * produces it — SPEC rule 11b, TIMESTAMP ↔ {@link LocalDateTime}. It is the identity of
 * the event and what the adapter deduplicates on. {@code createdAt} is when wiki
 * accepted the row. Two different facts, therefore two columns; collapsing them would
 * make a late report look like a late boundary.
 */
@Entity
@Table(name = "resource_action_results")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
@Check(name = "chk_resource_action_results_direction",
        constraints = "direction IN ('start', 'stop')")
@Check(name = "chk_resource_action_results_kind",
        constraints = "kind IN ('wol', 'command', 'webhook')")
@Check(name = "chk_resource_action_results_status",
        constraints = "status IN ('ok', 'failed', 'skipped_allowlist', 'skipped_duplicate')")
public class ResourceActionResult {

    /** The adapter performed the action. */
    public static final String STATUS_OK = "ok";

    /** The adapter tried and the attempt failed. */
    public static final String STATUS_FAILED = "failed";

    /**
     * The adapter refused: the command is not in its own local allowlist. This is the
     * security model of WIKI4AI-251 working, not failing — a string in the database is
     * not a command the host obeys.
     */
    public static final String STATUS_SKIPPED_ALLOWLIST = "skipped_allowlist";

    /** The adapter had already handled this boundary; the row is the dedup's evidence. */
    public static final String STATUS_SKIPPED_DUPLICATE = "skipped_duplicate";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Owning resource. {@code ON DELETE CASCADE} in V47. */
    @Column(name = "resource_id", nullable = false)
    private Long resourceId;

    /**
     * Which edge of the window the report is about: {@code start} or {@code stop} —
     * the same vocabulary {@link ResourceAction} uses. The API speaks the card's
     * {@code on_start}/{@code on_stop}; the translation lives in one service.
     */
    @Column(name = "direction", nullable = false, length = 8)
    private String direction;

    /**
     * The kind that was performed: {@code wol}, {@code command} or {@code webhook}.
     * DB CHECK, same closed vocabulary as V45 — a report about a kind nothing can
     * perform is not a report.
     */
    @Column(name = "kind", nullable = false, length = 16)
    private String kind;

    /**
     * The boundary this report belongs to ({@code at} of the due-actions row), naive UTC.
     * Not the time the adapter woke up: the boundary is the identity of the event.
     */
    @Column(name = "boundary_at", nullable = false)
    private LocalDateTime boundaryAt;

    /**
     * What the adapter concluded: {@code ok}, {@code failed}, {@code skipped_allowlist}
     * or {@code skipped_duplicate}. DB CHECK.
     */
    @Column(name = "status", nullable = false, length = 24)
    private String status;

    /**
     * One sentence for an operator: which allowlist entry, which error, which boundary.
     * VARCHAR(500) and not TEXT on purpose — a log line nobody reads because it is long
     * says nothing. The limit is enforced in the service and in the adapter.
     */
    @Column(name = "detail", length = 500)
    private String detail;

    /**
     * Which adapter reported, when it chose to say so (an operator runs two: the Mac mini
     * and the .207 box). Nullable — an unnamed adapter is still a valid report.
     */
    @Column(name = "adapter", length = 64)
    private String adapter;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    // ── No setters ───────────────────────────────────────────────────────────
    // A report is immutable: the adapter states an outcome once and wiki stores it.
    // Mutating a past report would rewrite what the host said it did, which is exactly
    // what a log exists to prevent. The service builds the row and saves it; nothing
    // else touches it.

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ResourceActionResult that = (ResourceActionResult) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "ResourceActionResult{"
                + "id=" + id
                + ", resourceId=" + resourceId
                + ", direction='" + direction + '\''
                + ", kind='" + kind + '\''
                + ", boundaryAt=" + boundaryAt
                + ", status='" + status + '\''
                + ", adapter='" + adapter + '\''
                + '}';
    }
}
