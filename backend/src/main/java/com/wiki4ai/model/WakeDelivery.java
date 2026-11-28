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
 * JPA entity of one wake decision (WIKI4AI-218 within WIKI4AI-225, migration V33).
 *
 * <h2>Append-only, and that is the point</h2>
 * A row is written for every decision the scheduler makes about an actor — including
 * the decisions <b>not</b> to send. An operator asking "why did agent X get one prompt
 * for five comments" needs to see the four rows marked {@code coalesced}; a log that
 * records only the sends cannot answer the one question the card's acceptance is about
 * ("5 komentárov za minútu → 1 prompt").
 *
 * <h2>No setters</h2>
 * The row is written once and never edited. {@code outcome} is a fact about a moment
 * in the past; rewriting it would rewrite history.
 *
 * <h2>{@code outcome} is a CHECK constraint</h2>
 * Unlike {@code adapter_type} on the config, this vocabulary is closed and produced in
 * exactly one place. Mirrored from V33 so the H2 test schema enforces it too.
 */
@Entity
@Table(name = "wake_deliveries",
        uniqueConstraints = @UniqueConstraint(name = "uq_wake_deliveries_idempotency_key",
                columnNames = "idempotency_key"))
@Check(name = "chk_wake_delivery_outcome",
        constraints = "outcome IN ('sent', 'coalesced', 'busy', 'failed', 'skipped')")
@Builder
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class WakeDelivery {

    public static final String OUTCOME_SENT = "sent";
    public static final String OUTCOME_COALESCED = "coalesced";
    public static final String OUTCOME_BUSY = "busy";
    public static final String OUTCOME_FAILED = "failed";
    public static final String OUTCOME_SKIPPED = "skipped";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "actor_id", nullable = false)
    private Long actorId;

    @Column(name = "adapter_type", nullable = false, length = 32)
    private String adapterType;

    /** One of the {@code OUTCOME_*} constants. */
    @Column(name = "outcome", nullable = false, length = 16)
    private String outcome;

    /** How many inbox entries the decision covered (0 when nothing was pending). */
    @Column(name = "entry_count", nullable = false)
    private int entryCount;

    /** Which inbox streams those entries came from, e.g. {@code mention,comment}. */
    @Column(name = "streams", length = 128)
    private String streams;

    /** Short human-readable reason or adapter error. Never a secret. */
    @Column(name = "detail", length = 512)
    private String detail;

    /**
     * WIKI4AI-225 MR2 (V46): the idempotency key of the delivery request that produced
     * this row. Null on every row written by the WIKI4AI-218 scheduler flow — the key
     * postdates it, and a unique index over nullable columns leaves those rows alone.
     */
    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    /**
     * WIKI4AI-225 MR2 (V46): SHA-256 hex of the delivered message. The coalescing rule
     * ("two close deliveries of the same message → one") compares this digest, so the
     * log never has to carry the message text and never has to fuzzy-match it.
     */
    @Column(name = "message_sha256", length = 64)
    private String messageSha256;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
