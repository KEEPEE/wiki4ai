package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * One row of {@code vault_read_audit} (V50) — the body of one element of
 * {@code GET /api/v1/vault-read-audit} (WIKI4AI-148).
 *
 * <h2>What this row is, and what it can never be</h2>
 * It is the forensic answer to "which agent read which vault entry, and when" — the
 * question the 2026-11-24 incident had no place to ask. The table stores metadata only:
 * ids, the operation, the granted flag, the entry's sensitive flag at read time, and the
 * instant. There is no title, no username, no group path and above all no ciphertext or
 * plaintext anywhere in this DTO, because there is none in the row it maps. A reader of
 * the audit learns <em>that</em> an entry was read and <em>which one by id</em>; the
 * entry's content never travels through this endpoint.
 *
 * <h2>The nullable ids are the point, not an oversight</h2>
 * {@code actorId} and {@code tokenId} are null when the actor was archived or the token
 * revoked after the read — V50 keeps the row through {@code ON DELETE SET NULL} precisely
 * so that revoking a credential cannot delete the evidence it produced. {@code entryId}
 * is null for a collection read (list/search/export) that carried no single entry.
 *
 * <h2>{@code granted} separates the two facts a forensic log must not merge</h2>
 * {@code true}: the entry's contents were served to the token. {@code false}: the token
 * probed an entry outside its grant and nothing was served — {@code entryId} then records
 * the probe, not a delivery. Incident forensics asks about the probes.
 *
 * <h2>{@code sensitive} is the flag at read time</h2>
 * The entry's V51 {@code sensitive} value as it stood when the read happened, so "who
 * ever read a sensitive entry" is answerable from the log alone even after the entry is
 * gone. Null when the read carried no single entry to flag.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class VaultReadAuditDTO {

    private Long id;

    /** The actor the reading token acted as; null when the actor was archived or the token was unbound. */
    private Long actorId;

    /** The {@code api_tokens} row that authenticated the read; null when the token was revoked. */
    private Long tokenId;

    /** The owner of the vault that was read. Never null — an audit row without an owner is noise. */
    private Long userId;

    /** The entry served (granted) or probed (refused); null for a collection read with no single entry. */
    private Long entryId;

    /** Which endpoint the read came through: {@code detail | list | search | export}. */
    private String operation;

    /** True when contents were served; false when the read was refused by the vault scope. */
    private boolean granted;

    /** The entry's sensitive flag at read time; null when the read carried no single entry. */
    private Boolean sensitive;

    /** When the read happened (naive field, TIMESTAMP convention of SPEC rule 11b). */
    private LocalDateTime createdAt;

    /** WIKI4AI-221: {@code createdAt} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }
}
