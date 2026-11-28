package com.wiki4ai.repository;

import com.wiki4ai.model.VaultReadAudit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Read side of the vault read audit (WIKI4AI-264).
 *
 * <p>The write side is {@code VaultReadAuditService}; this repository exists for the
 * forensic reads — "what did this actor read" and "who touched this entry" — which are
 * exactly the two indexes V50 creates.
 */
@Repository
public interface VaultReadAuditRepository extends JpaRepository<VaultReadAudit, Long> {

    List<VaultReadAudit> findByActorIdOrderByCreatedAtDesc(Long actorId);

    List<VaultReadAudit> findByEntryIdOrderByCreatedAtDesc(Long entryId);

    List<VaultReadAudit> findByUserIdOrderByCreatedAtDesc(Long userId);

    /**
     * Paged, filtered read of the audit for the admin overview of WIKI4AI-148.
     *
     * <p>JPQL with optional named parameters rather than derived methods: four filters
     * would mean sixteen derived names, and the WIKI4AI-144 reasoning in
     * {@code WorkItemRepository} (derived names cannot mis-infer a null parameter's type)
     * does not apply here — every parameter is also compared against a typed path
     * ({@code a.actorId}, {@code a.entryId}, {@code a.granted}, {@code a.operation}),
     * which pins its type for Hibernate on both H2 and postgres.
     *
     * <p>Ordering is {@code createdAt DESC, id DESC}: newest first for the forensic
     * reader, and the id tie-break keeps the page boundary deterministic when rows share
     * a timestamp — the same reasoning the timeline reads use. The equality filters land
     * on exactly the two composite indexes V50 creates
     * ({@code (actor_id, created_at)}, {@code (entry_id, created_at)}).
     *
     * <p>No {@code Sort} on the {@link Pageable}: the query carries the ORDER BY, and
     * putting it in both places only makes the generated SQL harder to read (the
     * convention of the comments read, WIKI4AI-151).
     */
    @Query("SELECT a FROM VaultReadAudit a WHERE "
            + "(:actorId IS NULL OR a.actorId = :actorId) AND "
            + "(:entryId IS NULL OR a.entryId = :entryId) AND "
            + "(:granted IS NULL OR a.granted = :granted) AND "
            + "(:operation IS NULL OR a.operation = :operation) "
            + "ORDER BY a.createdAt DESC, a.id DESC")
    Page<VaultReadAudit> searchPage(@Param("actorId") Long actorId,
                                    @Param("entryId") Long entryId,
                                    @Param("granted") Boolean granted,
                                    @Param("operation") String operation,
                                    Pageable pageable);

    /**
     * Keyset page of the inbox {@code vault} stream (WIKI4AI-151): granted reads of
     * sensitive entries that named a single entry, in the vault of {@code userId}, minus
     * the reads the reader itself performed.
     *
     * <p>Each predicate is one clause of the card's rule and nothing else:
     * <ul>
     *   <li>{@code granted = true} — a refused probe is evidence for the forensic log and
     *   not an event anybody should be notified of; the read never happened;</li>
     *   <li>{@code sensitive = true} — the flag of the entry at read time (V51); a null
     *   flag (a read that carried no single entry) is not sensitive by definition;</li>
     *   <li>{@code entry_id IS NOT NULL} — per-entry reads only. A collection read that
     *   served nothing writes one row with a null entry id (V50's comment is explicit that
     *   the read must not vanish from the log); there is no entry to name, so there is no
     *   episode to announce — the row stays in the log and out of the inbox;</li>
     *   <li>{@code user_id = :userId} — the vault of the reader's owner; another owner's
     *   audit is not this reader's business;</li>
     *   <li>{@code actor_id IS NULL OR actor_id <> :readerActorId} — the reader's own reads
     *   are its own doing and would be noise; a read attributed to no actor (an unbound
     *   token, an archived actor) is NOT the reader's own and is exactly the read the
     *   incident of 2026-11-24 asked about, so it is shown without a subject.</li>
     * </ul>
     *
     * <p>Order is the table's own id ascending — the keyset of the stream's cursor
     * position ({@code id > afterId}), the same arrangement as every other inbox stream.
     */
    @Query("SELECT a FROM VaultReadAudit a"
            + " WHERE a.userId = :userId"
            + " AND a.granted = true"
            + " AND a.sensitive = true"
            + " AND a.entryId IS NOT NULL"
            + " AND (a.actorId IS NULL OR a.actorId <> :readerActorId)"
            + " AND a.id > :afterId"
            + " ORDER BY a.id ASC")
    List<VaultReadAudit> findVaultStreamPage(@Param("userId") Long userId,
                                             @Param("readerActorId") Long readerActorId,
                                             @Param("afterId") Long afterId,
                                             Pageable pageable);
}
