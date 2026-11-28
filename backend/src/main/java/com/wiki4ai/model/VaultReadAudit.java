package com.wiki4ai.model;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;

import java.time.LocalDateTime;

/**
 * One audited vault read by an API token (WIKI4AI-264).
 *
 * <p>The incident of 2026-11-24 was not only a missing rule — it was an unreadable
 * history. {@code api_tokens.last_used_at} says a token did <i>something</i>; it does
 * not say which vault entry an agent read, or whether the agent merely probed for one it
 * was not granted. This row is the answer to "who read which entry, and when", written
 * only for {@code w4a_} token reads: a human's own vault page would flood the log on
 * every render, and the question the card asks is what the <i>agents</i> read.
 *
 * <p>{@code granted} separates the two facts that must not merge in a forensic log: a
 * read the token was allowed to make ({@code true}, the entry's contents were served)
 * and an attempt on an entry outside its scope ({@code false}, nothing was served and
 * {@code entryId} records the probe, not a delivery).
 *
 * <p>{@code actorId}, {@code tokenId} and {@code entryId} are nullable and the migration
 * keeps them through {@code ON DELETE SET NULL}: the audit must outlive the revocation of
 * the token and the removal of the entry it names. Deleting evidence by revoking the
 * credential that produced it is the exact loss the V18 rework closed on the other side.
 *
 * <p>Timestamps use {@link LocalDateTime} against the {@code TIMESTAMP} column of V50
 * (SPEC rule 11b) — the postgres profile runs {@code ddl-auto=validate} and a time-zone
 * type would stop the backend at startup.
 */
@Entity
@Table(name = "vault_read_audit")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
// The same CHECK as V50 declares. The test profile builds its schema from the entities
// (Flyway is off on H2), so an invariant living only in PostgreSQL could not be tested
// at all — the arrangement V25 established for `capacity`.
@Check(name = "ck_vault_read_audit_operation",
        constraints = "operation IN ('detail','list','search','export')")
public class VaultReadAudit {

    /** A single entry fetched by id ({@code GET /entries/{id}}). */
    public static final String OPERATION_DETAIL = "detail";

    /** The full list ({@code GET /entries}). */
    public static final String OPERATION_LIST = "list";

    /** A search ({@code GET /search}). */
    public static final String OPERATION_SEARCH = "search";

    /** An export ({@code GET /export}). */
    public static final String OPERATION_EXPORT = "export";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** The actor the token acts as; null for an unbound token. */
    @Column(name = "actor_id")
    private Long actorId;

    /** The {@code api_tokens} row that authenticated the request. */
    @Column(name = "token_id")
    private Long tokenId;

    /** The owner of the vault that was read. Never null — an audit without an owner is noise. */
    @Column(name = "user_id", nullable = false)
    private Long userId;

    /** The entry served (granted) or probed (denied); null for a collection read with no results. */
    @Column(name = "entry_id")
    private Long entryId;

    /** Which endpoint the read came through. Closed vocabulary, CHECK-mirrored from V50. */
    @Column(name = "operation", nullable = false, length = 16)
    private String operation;

    /** True when the entry's contents were served; false when the read was refused by scope. */
    @Column(name = "granted", nullable = false)
    @Builder.Default
    private boolean granted = true;

    /**
     * The entry's {@code sensitive} flag (V51) at read time; null when the read carried
     * no single entry to flag. Lets "who ever read a sensitive entry" be answered from
     * the log alone, which is what remains while the inbox notification is a follow-up.
     */
    @Column(name = "sensitive")
    private Boolean sensitive;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        // Only fill in when the caller did not provide a value, so a test-constructed
        // row keeps its own timestamp (same pattern as ApiToken and Actor).
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }
}
