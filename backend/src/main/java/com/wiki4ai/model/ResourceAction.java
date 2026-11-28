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
import java.util.Objects;

/**
 * JPA entity of one declared action on one edge of a resource's window
 * (WIKI4AI-251 MR2, migration V45).
 *
 * <h2>Wiki stores and publishes; it never executes</h2>
 * This row is a statement addressed to an <b>adapter</b>: "when this resource's window
 * opens, wake it with {@code wol} to this MAC; when it closes, run that command / post
 * to that url". Nothing in this repository dials a MAC address, opens an SSH session or
 * sends an HTTP request on behalf of a schedule. The adapter reads the declaration
 * through {@code GET /api/v1/resources/due-actions} and performs it. That separation is
 * the whole reason the row exists as data instead of as a hook: a wiki that executes is
 * a wiki that needs credentials for hosts it has no business touching, and a wiki that
 * only declares can be wrong about a host without ever being blamed for touching it.
 *
 * <h2>{@code kind=command}: the adapter runs its own allowlist, never this column</h2>
 * A {@code command} row is a request wiki <b>publishes</b> and never a command wiki runs:
 * no code in this repository opens a shell on {@code payload.host}. The adapter on that
 * host may execute only commands its <b>own local allowlist</b> names there — never an
 * arbitrary string read out of this table. {@code payload.cmd} is therefore an identifier
 * the two sides must already agree on, not an instruction the host obeys: a row written by
 * a mistaken or compromised admin cannot become a remote shell, because the host decides
 * what it performs and wiki holds no credential with which to perform anything. Review
 * 2586 on !120 asked for this rule where the adapter is implemented; the migration is
 * frozen (D-105), so the rule lives here and on the API surface instead.
 *
 * <h2>One row per (resource, direction)</h2>
 * {@code (resource_id, direction)} is UNIQUE in V43's successor and mirrored here, so
 * {@code PUT /api/v1/resources/{key}/actions} is a replacement of both edges rather
 * than an insert that can duplicate. A resource has at most one open-edge action and at
 * most one close-edge action; two would make "what do I do at 21:30" unanswerable.
 *
 * <h2>{@code kind} is a closed vocabulary with a CHECK</h2>
 * Unlike the free-text vocabularies of foreign systems elsewhere in this schema, every
 * value of {@code kind} has a written rule here for what its payload must contain
 * ({@code wol} → {@code mac}, {@code command} → {@code host} and {@code cmd},
 * {@code webhook} → {@code url}). Accepting a fourth kind without that rule is exactly
 * the silent hole a CHECK closes. The payload itself is validated in the service and
 * stored as canonical JSON text — the same shape {@code work_item_comments.payload}
 * (V22) uses, and for the same reason: H2, which builds the test schema from the
 * entities, has no JSONB type.
 *
 * <h2>Time columns</h2>
 * {@code createdAt}/{@code updatedAt} are {@link LocalDateTime} on TIMESTAMP columns
 * like every other entity here (SPEC rule 11b). The row carries no instant of its own:
 * WHEN the action fires is computed from the resource's schedule by
 * {@code ResourceScheduleCalculator}, never copied onto this row — a copied boundary
 * would go stale the moment the schedule or an override changed.
 */
@Entity
@Table(name = "resource_actions",
        uniqueConstraints = @UniqueConstraint(name = "uq_resource_actions_resource_direction",
                columnNames = {"resource_id", "direction"}))
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
@Check(name = "chk_resource_actions_direction", constraints = "direction IN ('start', 'stop')")
@Check(name = "chk_resource_actions_kind", constraints = "kind IN ('wol', 'command', 'webhook')")
public class ResourceAction {

    /** The edge of the window at which the resource starts being available. */
    public static final String DIRECTION_START = "start";

    /** The edge of the window at which the resource stops being available. */
    public static final String DIRECTION_STOP = "stop";

    /** Wake a machine by its MAC address. Payload: {@code {"mac": "AA:BB:CC:DD:EE:FF"}}. */
    public static final String KIND_WOL = "wol";

    /**
     * Run a command on a named host. Payload: {@code {"host": "...", "cmd": "..."}}.
     * Wiki only publishes it: the adapter on that host may run only commands its own
     * local allowlist names there, never an arbitrary string read out of this row.
     */
    public static final String KIND_COMMAND = "command";

    /** Post to a URL. Payload: {@code {"url": "https://..."}}. */
    public static final String KIND_WEBHOOK = "webhook";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Owning resource. {@code ON DELETE CASCADE} in V45. */
    @Column(name = "resource_id", nullable = false)
    private Long resourceId;

    /** Which edge this action belongs to: {@code start} or {@code stop}. DB CHECK. */
    @Column(name = "direction", nullable = false, length = 8)
    private String direction;

    /**
     * What kind of action it is: {@code wol}, {@code command} or {@code webhook}. DB CHECK.
     * The kind also says who may carry it out: wiki publishes all three, and for
     * {@code command} the adapter on the host runs only what its own allowlist names.
     */
    @Column(name = "kind", nullable = false, length = 16)
    private String kind;

    /**
     * The kind's own fields as canonical JSON text, validated by the service before it
     * gets here and stored verbatim so a GET answers with what the caller declared.
     * TEXT, not jsonb: H2 2.2 has no JSONB and the test schema is built from entities.
     * Being stored here says nothing about being executed: a {@code cmd} in this column is
     * a published request the adapter matches against its own allowlist, not a string any
     * component of wiki hands to a shell.
     */
    @Column(name = "payload", columnDefinition = "TEXT")
    private String payload;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    // ── Setters (service layer only) ──────────────────────────────────────────
    // Deliberately absent: setId, setResourceId, setCreatedAt. The service creates the
    // row for a resource it just loaded and for the direction the request named;
    // nothing else may repoint it.

    public void setDirection(String direction) {
        this.direction = direction;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public void setPayload(String payload) {
        this.payload = payload;
    }

    /** Whether this row is the action of the window's open edge. */
    public boolean isStart() {
        return DIRECTION_START.equals(direction);
    }

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ResourceAction that = (ResourceAction) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "ResourceAction{"
                + "id=" + id
                + ", resourceId=" + resourceId
                + ", direction='" + direction + '\''
                + ", kind='" + kind + '\''
                + ", payload='" + payload + '\''
                + '}';
    }
}
