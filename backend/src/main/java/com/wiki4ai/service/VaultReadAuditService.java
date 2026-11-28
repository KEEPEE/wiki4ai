package com.wiki4ai.service;

import com.wiki4ai.model.VaultReadAudit;
import com.wiki4ai.repository.VaultReadAuditRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Writes the vault read audit (WIKI4AI-264, table V50).
 *
 * <p><b>Who is audited.</b> Only reads made by a hashed API token ({@code w4a_}). The
 * caller in {@code VaultController} knows which it is — the same
 * {@code ApiTokenAuthenticationDetails} the authorization gate branches on — and this
 * service never sees a human read at all. A human browsing their own vault page would
 * append a row on every render and drown the one question the log exists to answer:
 * what did the agents read.
 *
 * <p><b>One row per entry, not one row per request.</b> The forensic question is
 * "who touched entry 24", and a row that says "an actor listed the vault" cannot answer
 * it. A collection read with no granted entries still writes one row with a null
 * {@code entryId}: the read happened, and an empty result must not erase it from the log.
 *
 * <p><b>Same transaction as the read.</b> An audit that can fail without failing the
 * request is an audit that silently stops existing. The read already costs a database
 * round trip; sharing its transaction adds no new failure mode and guarantees that a
 * served entry has a row and a refused probe has one too.
 */
@Service
@RequiredArgsConstructor
@Transactional
public class VaultReadAuditService {

    private final VaultReadAuditRepository repository;

    /** One entry a collection read served: its id and its {@code sensitive} flag at read time. */
    public record ReadTarget(Long entryId, Boolean sensitive) {
    }

    /**
     * A single-entry read: granted (contents served, {@code sensitive} known) or refused
     * by scope (nothing served, the entry id records the probe).
     */
    public void recordDetail(Long actorId, Long tokenId, Long userId, Long entryId,
                             boolean granted, Boolean sensitive) {
        repository.save(VaultReadAudit.builder()
                .actorId(actorId)
                .tokenId(tokenId)
                .userId(userId)
                .entryId(entryId)
                .operation(VaultReadAudit.OPERATION_DETAIL)
                .granted(granted)
                .sensitive(sensitive)
                .build());
    }

    /**
     * A collection read (list / search / export) that passed the vault gate. One row per
     * served entry; one row with a null entry id when the grant covered nothing.
     */
    public void recordCollection(Long actorId, Long tokenId, Long userId, String operation,
                                 List<ReadTarget> served) {
        if (served == null || served.isEmpty()) {
            repository.save(VaultReadAudit.builder()
                    .actorId(actorId)
                    .tokenId(tokenId)
                    .userId(userId)
                    .operation(operation)
                    .granted(true)
                    .build());
            return;
        }
        for (ReadTarget target : served) {
            repository.save(VaultReadAudit.builder()
                    .actorId(actorId)
                    .tokenId(tokenId)
                    .userId(userId)
                    .entryId(target.entryId())
                    .operation(operation)
                    .granted(true)
                    .sensitive(target.sensitive())
                    .build());
        }
    }
}
