package com.wiki4ai.service;

import com.wiki4ai.model.VaultReadAudit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-151: the deduplication of the {@code vault} inbox stream, tested directly on
 * the rows — the integration test proves the same collapse through the API, this one
 * pins the shape so a change to the representative or the pair key fails with a message
 * about the collapse itself, not about a page.
 *
 * <p>The rule: one item per {@code (actor, entry)} pair inside a page, represented by the
 * <b>last</b> row of the pair (rows arrive ordered by id ascending, and the item should
 * carry the newest {@code created_at} of the episode). The pair key includes the actor:
 * two agents reading one entry are two episodes, and a read attributed to no actor is a
 * pair of its own — an unbound token is not the same reader as any bound one.
 *
 * <p>The filter clauses (granted / sensitive / entry_id / user_id / not-own-read) are
 * clauses of the repository query and are pinned by the integration test, where the rows
 * come from the production write path; a unit test of JPQL would test Hibernate, not the
 * rule.
 */
@DisplayName("WIKI4AI-151: the vault stream collapses one (actor, entry) pair to one item")
class ActorInboxVaultDedupTest {

    private static VaultReadAudit row(long id, Long actorId, Long entryId) {
        return VaultReadAudit.builder()
                .id(id)
                .actorId(actorId)
                .entryId(entryId)
                .userId(1L)
                .operation(VaultReadAudit.OPERATION_DETAIL)
                .granted(true)
                .sensitive(true)
                .build();
    }

    @Test
    @DisplayName("three reads of one (actor, entry) collapse to the LAST row of the run")
    void onePairCollapsesToItsLastRow() {
        List<VaultReadAudit> kept = ActorInboxService.dedupVaultRows(
                List.of(row(10L, 7L, 3L), row(11L, 7L, 3L), row(12L, 7L, 3L)));

        assertThat(kept).extracting(VaultReadAudit::getId).containsExactly(12L);
    }

    @Test
    @DisplayName("two agents reading the same entry are two episodes, in first-seen order")
    void differentActorsSameEntryStaySeparate() {
        List<VaultReadAudit> kept = ActorInboxService.dedupVaultRows(
                List.of(row(10L, 7L, 3L), row(11L, 8L, 3L), row(12L, 7L, 3L)));

        assertThat(kept).extracting(VaultReadAudit::getId).containsExactly(11L, 12L);
    }

    @Test
    @DisplayName("one agent walking several entries is one episode per entry")
    void sameActorDifferentEntriesStaySeparate() {
        List<VaultReadAudit> kept = ActorInboxService.dedupVaultRows(
                List.of(row(10L, 7L, 3L), row(11L, 7L, 4L), row(12L, 7L, 3L)));

        assertThat(kept).extracting(VaultReadAudit::getId).containsExactly(11L, 12L);
    }

    @Test
    @DisplayName("a read by no actor is a pair of its own — never merged with a bound reader")
    void nullActorIsItsOwnPair() {
        List<VaultReadAudit> kept = ActorInboxService.dedupVaultRows(
                List.of(row(10L, null, 3L), row(11L, 7L, 3L), row(12L, null, 3L)));

        assertThat(kept).extracting(VaultReadAudit::getId).containsExactly(11L, 12L);
    }

    @Test
    @DisplayName("an empty page stays empty — dedup invents nothing")
    void emptyPageStaysEmpty() {
        assertThat(ActorInboxService.dedupVaultRows(List.of())).isEmpty();
    }
}
