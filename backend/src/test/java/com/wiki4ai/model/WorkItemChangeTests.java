package com.wiki4ai.model;

import com.wiki4ai.repository.WorkItemChangeRepository;
import com.wiki4ai.repository.WorkItemRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WIKI4AI-230: the data model of work item ↔ MR/PR (V30).
 *
 * <h2>What is enforced where, and why the test says so</h2>
 * The H2 test schema is built from the entities (Flyway is off on H2), so the UNIQUE
 * natural key and the two CHECKs of V30 exist here only because the entity mirrors them
 * ({@code @Check} + {@code @Column(unique)} equivalents in the migration). That is the
 * arrangement V25 established for exactly this reason. What H2 does <b>not</b> have is
 * the foreign key {@code work_item_id → work_items(id) ON DELETE CASCADE} and
 * {@code depends_on_change_id → work_item_changes(id) ON DELETE SET NULL}: those are
 * declared in V30 on plain id columns, and no JPA association exists to generate them.
 * Cascade behaviour is therefore asserted on PostgreSQL only — the migration chain runs
 * there in {@code VaultV2SchemaPostgresTests} and in the deployed dev stack. This class
 * does not pretend to cover it.
 *
 * <h2>Cleanup is scoped, not global</h2>
 * The flaky failure diagnosed on 2026-11-21 (WI 6 #810) was one test class deleting
 * rows another class still referenced. This class therefore deletes <b>only its own</b>
 * rows, by the work item ids it created, before and after each test — it must not become
 * the polluter that breaks somebody else's {@code deleteAll()}.
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("WIKI4AI-230: work_item_changes (V30)")
class WorkItemChangeTests {

    private static final long PROJECT = 90230L;

    /**
     * Work item ids this class created. Static because JUnit5 builds a fresh instance
     * per test method, so an instance field cannot carry the ids from one test to the
     * next cleanup — and the shared in-memory H2 ({@code jdbc:h2:mem:testdb},
     * {@code DB_CLOSE_DELAY=-1}) outlives the test. Measured: with an instance field the
     * first run left rows behind and a later test found two rows for one natural key.
     */
    private static final List<Long> CREATED_WORK_ITEMS =
            Collections.synchronizedList(new ArrayList<>());

    @Autowired WorkItemChangeRepository changes;
    @Autowired WorkItemRepository workItems;
    @Autowired JdbcTemplate jdbc;

    private Long wiA;
    private Long wiB;

    @BeforeEach
    void setUp() {
        cleanOwnRows();
        wiA = saveWorkItem("230 stack head");
        wiB = saveWorkItem("230 stacked behind");
    }

    @AfterEach
    void tearDown() {
        cleanOwnRows();
    }

    /**
     * Deletes only what this class wrote — its own changes and its own work items.
     * Never {@code deleteAll()}: the flaky main pipeline of 2026-11-21 (WI 6 #810) was
     * one class wiping rows another class still referenced, and a class that came here
     * to fix invariants must not become the next source of that.
     */
    private void cleanOwnRows() {
        for (Long id : CREATED_WORK_ITEMS) {
            changes.deleteAll(changes.findByWorkItemIdOrderByIdAsc(id));
        }
        CREATED_WORK_ITEMS.clear();
        workItems.findAll().stream()
                .filter(w -> Long.valueOf(PROJECT).equals(w.getProjectId()))
                .forEach(workItems::delete);
        workItems.flush();
        changes.flush();
    }

    private Long saveWorkItem(String title) {
        WorkItem w = WorkItem.builder()
                .projectId(PROJECT)
                .title(title + " " + System.nanoTime())
                .status(WorkItem.STATUS_BACKLOG)
                .priority("medium")
                .build();
        Long id = workItems.saveAndFlush(w).getId();
        CREATED_WORK_ITEMS.add(id);
        return id;
    }

    private WorkItemChange change(Long wi, String provider, String projectRef, long iid) {
        return WorkItemChange.builder()
                .workItemId(wi)
                .provider(provider)
                .projectRef(projectRef)
                .iid(iid)
                .branch("feature/" + iid)
                .build();
    }

    @Nested
    @DisplayName("prírodný kľúč (provider, projekt, iid)")
    class NaturalKey {

        @Test
        @DisplayName("ten istý MR dvakrát nedá dva riadky — počítadlo MR je počítadlo zmien")
        void duplicateNaturalKeyIsRejected() {
            changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 6L));

            assertThatThrownBy(() -> changes.saveAndFlush(
                    change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 6L)))
                    .isInstanceOf(DataIntegrityViolationException.class);

            assertThat(changes.countByWorkItemId(wiA)).isEqualTo(1);
        }

        @Test
        @DisplayName("rovnaké iid v inom projektom alebo provideri je iná zmena")
        void sameIidInDifferentProjectOrProviderIsDistinct() {
            changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 6L));
            changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "flutter/app", 6L));
            changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITHUB, "services/wiki4ai", 6L));

            assertThat(changes.countByWorkItemId(wiA)).isEqualTo(3);
        }

        @Test
        @DisplayName("upsert nájde existujúcu zmenu presným kľúčom")
        void lookupByNaturalKeyFindsTheRow() {
            changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 7L));

            var found = changes.findByProviderAndProjectRefAndIid(
                    WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 7L);

            assertThat(found).isPresent();
            assertThat(found.get().naturalKey()).isEqualTo("gitlab:services/wiki4ai!7");
        }
    }

    @Nested
    @DisplayName("zrkadlené stavové stĺpce")
    class MirroredState {

        @Test
        @DisplayName("nová zmena je opened / unknown / bez konfliktov, target main")
        void defaultsAreHonestAboutNotKnowing() {
            var saved = changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 8L));

            // 'unknown' nie je 'failed': kým sme CI nevideli, nevieme nič.
            assertThat(saved.getState()).isEqualTo(WorkItemChange.STATE_OPENED);
            assertThat(saved.getCiStatus()).isEqualTo(WorkItemChange.CI_UNKNOWN);
            assertThat(saved.getTargetBranch()).isEqualTo(WorkItemChange.DEFAULT_TARGET_BRANCH);
            assertThat(saved.isHasConflicts()).isFalse();
            assertThat(saved.getBehindMain()).isZero();
            assertThat(saved.getCreatedAt()).isNotNull();
            assertThat(saved.getUpdatedAt()).isNotNull();
        }

        @Test
        @DisplayName("mirrorState posunie zrkadlené stĺpce a updatedAt")
        void mirrorStateMovesOnlyMirroredColumns() {
            var saved = changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 9L));
            var before = saved.getUpdatedAt();

            saved.mirrorState(WorkItemChange.STATE_MERGED, WorkItemChange.CI_SUCCESS, false, 3);
            changes.saveAndFlush(saved);
            var reread = changes.findById(saved.getId()).orElseThrow();

            assertThat(reread.getState()).isEqualTo(WorkItemChange.STATE_MERGED);
            assertThat(reread.getCiStatus()).isEqualTo(WorkItemChange.CI_SUCCESS);
            assertThat(reread.getBehindMain()).isEqualTo(3);
            assertThat(reread.getBranch()).isEqualTo("feature/9");
            assertThat(reread.getUpdatedAt()).isAfterOrEqualTo(before);
        }

        @Test
        @DisplayName("záporné behind_main odmietne entita skôr, než niečo napíše")
        void negativeBehindMainIsRejectedByTheEntity() {
            var saved = changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 10L));

            assertThatThrownBy(() -> saved.mirrorState(
                    WorkItemChange.STATE_OPENED, WorkItemChange.CI_RUNNING, false, -1))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("behind_main");
        }
    }

    @Nested
    @DisplayName("zásoba MR (stacked) cez depends_on_change_id")
    class StackOrder {

        @Test
        @DisplayName("entita odmietne závislosť samej od seba čitateľnou vetou")
        void entityRejectsSelfDependency() {
            var head = changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 11L));

            assertThatThrownBy(() -> head.dependsOn(head.getId()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("sama od seba");
        }

        @Test
        @DisplayName("CHECK z V30 drží aj proti priamuemu SQL, nie len proti entite")
        void databaseCheckRejectsSelfDependencyWrittenBypassingTheEntity() {
            var head = changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 12L));

            // Entitná stráž by toto nepustila, takže test musí obísť entitu — inak by
            // CHECK z V30 nebol otestovaný vôbec a zajtra by niekto mizol @Check s
            // tým, že "veď entita to rieši".
            assertThatThrownBy(() -> jdbc.update(
                    "UPDATE work_item_changes SET depends_on_change_id = id WHERE id = ?",
                    head.getId()))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        @DisplayName("hlava zásoby je zmena, na ktorú nikto nečaká")
        void stackRootIsTheChangeNothingWaitsFor() {
            var head = changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 6L));
            var second = change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 7L);
            second.dependsOn(head.getId());
            changes.saveAndFlush(second);

            List<WorkItemChange> roots = changes.findByWorkItemIdAndDependsOnChangeIdIsNullOrderByIdAsc(wiA);
            assertThat(roots).hasSize(1);
            assertThat(roots.get(0).getIid()).isEqualTo(6L);

            assertThat(changes.findByDependsOnChangeId(head.getId()))
                    .extracting(WorkItemChange::getIid)
                    .containsExactly(7L);
        }

        @Test
        @DisplayName("zoznam zmien work itemu je stabilný a patrí len jemu")
        void listIsStableAndScopedToTheWorkItem() {
            changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 21L));
            changes.saveAndFlush(change(wiA, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 22L));
            changes.saveAndFlush(change(wiB, WorkItemChange.PROVIDER_GITLAB, "services/wiki4ai", 23L));

            assertThat(changes.findByWorkItemIdOrderByIdAsc(wiA))
                    .extracting(WorkItemChange::getIid)
                    .containsExactly(21L, 22L);
            assertThat(changes.findByWorkItemIdOrderByIdAsc(wiB))
                    .extracting(WorkItemChange::getIid)
                    .containsExactly(23L);
        }
    }
}
