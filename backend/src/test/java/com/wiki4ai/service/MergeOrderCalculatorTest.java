package com.wiki4ai.service;

import com.wiki4ai.model.WorkItemChange;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Merge readiness and order over the mirrored columns of {@link WorkItemChange}
 * (WIKI4AI-230, part 4b).
 * <p>
 * The test that carries the acceptance sentence is
 * {@code stackedPairGivesAnOrderAndNotAYesNo}: two green, approved MRs where the
 * second depends on the first must produce <b>order !6 → !7</b> with only !6
 * mergeable right now. A calculator that answers "both ready" is wrong in a way
 * the director would discover by merging a broken main — which is the failure
 * this card exists to prevent.
 */
@DisplayName("MergeOrderCalculator (WIKI4AI-230/4b)")
class MergeOrderCalculatorTest {

    private static final Map<Long, ReviewVerdict> CLEARED =
            Map.of(1L, ReviewVerdict.OK, 2L, ReviewVerdict.OK, 3L, ReviewVerdict.OK);

    /** A green, conflict-free, open change. Verdicts are supplied separately. */
    private static WorkItemChange change(long id, long iid) {
        return WorkItemChange.builder()
                .id(id)
                .workItemId(1L)
                .provider(WorkItemChange.PROVIDER_GITLAB)
                .projectRef("services/wiki4ai")
                .iid(iid)
                .branch("wiki4ai-branch-" + iid)
                .targetBranch("main")
                .state(WorkItemChange.STATE_OPENED)
                .ciStatus(WorkItemChange.CI_SUCCESS)
                .hasConflicts(false)
                .behindMain(0)
                .build();
    }

    private static WorkItemChange depending(long id, long iid, long dependsOnId) {
        WorkItemChange c = change(id, iid);
        c.dependsOn(dependsOnId);
        return c;
    }

    private static MergePlan plan(List<WorkItemChange> changes, Map<Long, ReviewVerdict> verdicts) {
        return MergeOrderCalculator.plan(changes, verdicts);
    }

    @Nested
    @DisplayName("jedna zmena")
    class Single {

        @Test
        @DisplayName("zelená bez konfliktov s verdiktom je pripravená a mergovateľná hneď")
        void greenApprovedIsReadyNow() {
            MergePlan plan = plan(List.of(change(1L, 6L)), CLEARED);

            assertThat(plan.gateOf(1L)).isEqualTo(MergeGate.READY);
            assertThat(plan.order()).containsExactly(1L);
            assertThat(plan.mergeableNow()).containsExactly(1L);
            assertThat(plan.isFullyReady()).isTrue();
        }

        @Test
        @DisplayName("CI beží, je červený alebo neznámy — to zelené nie je")
        void ciStatusDecides() {
            WorkItemChange running = change(1L, 6L);
            running.mirrorState(WorkItemChange.STATE_OPENED, WorkItemChange.CI_RUNNING, false, 0);
            WorkItemChange failed = change(1L, 6L);
            failed.mirrorState(WorkItemChange.STATE_OPENED, WorkItemChange.CI_FAILED, false, 0);
            WorkItemChange unknown = change(1L, 6L);
            unknown.mirrorState(WorkItemChange.STATE_OPENED, WorkItemChange.CI_UNKNOWN, false, 0);

            assertThat(plan(List.of(running), CLEARED).gateOf(1L)).isEqualTo(MergeGate.CI_PENDING);
            assertThat(plan(List.of(failed), CLEARED).gateOf(1L)).isEqualTo(MergeGate.CI_FAILED);
            assertThat(plan(List.of(unknown), CLEARED).gateOf(1L))
                    .as("unknown fails closed — D-93/D-96 robia zelenú pipeline podmienkou merge, "
                            + "a „neprečítali sme to“ zelená nie je")
                    .isEqualTo(MergeGate.CI_UNKNOWN);
        }

        @Test
        @DisplayName("konflikt blokuje, aj keď je všetko ostatné zelené")
        void conflictsBlock() {
            WorkItemChange c = change(1L, 6L);
            c.mirrorState(WorkItemChange.STATE_OPENED, WorkItemChange.CI_SUCCESS, true, 0);

            assertThat(plan(List.of(c), CLEARED).gateOf(1L)).isEqualTo(MergeGate.CONFLICTS);
        }

        @Test
        @DisplayName("bez review a s blockerom sa nemerguje, ok-with-notes áno")
        void reviewVerdictDecides() {
            assertThat(plan(List.of(change(1L, 6L)), Map.of()).gateOf(1L))
                    .isEqualTo(MergeGate.REVIEW_PENDING);
            assertThat(plan(List.of(change(1L, 6L)),
                    Map.of(1L, ReviewVerdict.BLOCKER)).gateOf(1L))
                    .isEqualTo(MergeGate.REVIEW_BLOCKER);
            assertThat(plan(List.of(change(1L, 6L)),
                    Map.of(1L, ReviewVerdict.OK_WITH_NOTES)).gateOf(1L))
                    .as("ok-with-notes clears — inak by každý poznámkový verdikt znamenal re-review")
                    .isEqualTo(MergeGate.READY);
        }

        @Test
        @DisplayName("zaostavanie za main sa hlási, ale neblokuje — to nie je moje rozhodnutie")
        void staleBaseIsReportedNotEnforced() {
            WorkItemChange c = change(1L, 6L);
            c.mirrorState(WorkItemChange.STATE_OPENED, WorkItemChange.CI_SUCCESS, false, 3);

            MergePlan plan = plan(List.of(c), CLEARED);

            assertThat(plan.gateOf(1L)).isEqualTo(MergeGate.READY);
            assertThat(plan.staleBase()).containsExactly(1L);
        }

        @Test
        @DisplayName("D-99: projekt s requireUpToDateBase=true blokuje zaostalý základ")
        void requireUpToDateBaseBlocksWhenProjectOptsIn() {
            WorkItemChange c = change(1L, 6L);
            c.mirrorState(WorkItemChange.STATE_OPENED, WorkItemChange.CI_SUCCESS, false, 3);

            MergePlan plan = MergeOrderCalculator.plan(List.of(c), CLEARED, true);

            assertThat(plan.gateOf(1L)).isEqualTo(MergeGate.STALE_BASE_REQUIRED);
            // Blokuje a zároveň to hlási — agent bez tejto informácie by hádal,
            // či má rebase urobiť on, alebo počkať na závislosť.
            assertThat(plan.staleBase()).containsExactly(1L);
            assertThat(plan.order()).isEmpty();
            assertThat(plan.mergeableNow()).isEmpty();
        }

        @Test
        @DisplayName("D-99: aktuálny základ prejde aj pri prísnej politike")
        void upToDateBasePassesUnderStrictPolicy() {
            WorkItemChange c = change(1L, 6L);
            c.mirrorState(WorkItemChange.STATE_OPENED, WorkItemChange.CI_SUCCESS, false, 0);

            MergePlan plan = MergeOrderCalculator.plan(List.of(c), CLEARED, true);

            assertThat(plan.gateOf(1L)).isEqualTo(MergeGate.READY);
            assertThat(plan.staleBase()).isEmpty();
        }

        @Test
        @DisplayName("D-99: zmena, ktorá nemôže mergovať kvôli základu, neodblokí závislosť")
        void staleBaseUnderStrictPolicyDoesNotSatisfyDependent() {
            WorkItemChange base = change(1L, 6L);
            base.mirrorState(WorkItemChange.STATE_OPENED, WorkItemChange.CI_SUCCESS, false, 2);
            WorkItemChange dependent = depending(2L, 7L, 1L);

            MergePlan plan = MergeOrderCalculator.plan(List.of(base, dependent), CLEARED, true);

            assertThat(plan.gateOf(1L)).isEqualTo(MergeGate.STALE_BASE_REQUIRED);
            // Druhá zmena je v poriadku sama o sebe — bráni jej prvá. Fixpoint ju
            // nesmie preložiť na READY, lebo STALE_BASE_REQUIRED nič neodblokí.
            assertThat(plan.gateOf(2L)).isEqualTo(MergeGate.DEPENDENCY_UNMET);
        }

        @Test
        @DisplayName("D-99: dvojargumentová plan() je default false — nič sa nemení, ak projekt nevstúpil")
        void twoArgumentOverloadKeepsTheOldBehaviour() {
            WorkItemChange c = change(1L, 6L);
            c.mirrorState(WorkItemChange.STATE_OPENED, WorkItemChange.CI_SUCCESS, false, 3);

            assertThat(MergeOrderCalculator.plan(List.of(c), CLEARED).gateOf(1L))
                    .isEqualTo(MergeGate.READY);
        }

        @Test
        @DisplayName("zmena bez id sa preskočí, lebo na id bez id sa nedá odkázať")
        void unsavedChangeIsSkipped() {
            WorkItemChange unsaved = WorkItemChange.builder()
                    .provider(WorkItemChange.PROVIDER_GITLAB)
                    .projectRef("services/wiki4ai")
                    .iid(9L)
                    .build();

            MergePlan plan = plan(List.of(unsaved), Map.of());

            assertThat(plan.order()).isEmpty();
            assertThat(plan.gates()).isEmpty();
        }
    }

    @Nested
    @DisplayName("stacked zmeny — poradie, nie áno/not")
    class Stacked {

        @Test
        @DisplayName("dva zelené schválené MR s závislosťou: poradie !6 → !7, mergovateľný je len !6")
        void stackedPairGivesAnOrderAndNotAYesNo() {
            WorkItemChange first = change(1L, 6L);
            WorkItemChange second = depending(2L, 7L, 1L);

            MergePlan plan = plan(List.of(first, second), CLEARED);

            assertThat(plan.order())
                    .as("to je veta z akceptácie: „pripravené na merge v poradí !6 → !7“")
                    .containsExactly(1L, 2L);
            assertThat(plan.mergeableNow())
                    .as("druhý sa zmeruje až keď sa zmeruje prvý — inak by kalkulačka "
                            + "povedala „obe pripravené“ a main by skončil červený")
                    .containsExactly(1L);
            assertThat(plan.gateOf(2L)).isEqualTo(MergeGate.READY);
        }

        @Test
        @DisplayName("závislosť už zmeraná → dependent je mergovateľný hneď")
        void mergedDependencySatisfiesImmediately() {
            WorkItemChange merged = change(1L, 6L);
            merged.mirrorState(WorkItemChange.STATE_MERGED, WorkItemChange.CI_SUCCESS, false, 0);
            WorkItemChange dependent = depending(2L, 7L, 1L);

            MergePlan plan = plan(List.of(merged, dependent), CLEARED);

            assertThat(plan.gateOf(1L)).isEqualTo(MergeGate.MERGED);
            assertThat(plan.order()).containsExactly(2L);
            assertThat(plan.mergeableNow()).containsExactly(2L);
        }

        @Test
        @DisplayName("reťazec troch zmien: poradie A → B → C, mergovateľná je len A")
        void threeChainOrdersTransitively() {
            WorkItemChange a = change(1L, 6L);
            WorkItemChange b = depending(2L, 7L, 1L);
            WorkItemChange c = depending(3L, 8L, 2L);

            MergePlan plan = plan(List.of(a, b, c), CLEARED);

            assertThat(plan.order()).containsExactly(1L, 2L, 3L);
            assertThat(plan.mergeableNow()).containsExactly(1L);
        }

        @Test
        @DisplayName("zavretá závislosť nedokáže uspokojiť nič — dependent ostáva zablokovaný")
        void closedDependencyNeverSatisfies() {
            WorkItemChange closed = change(1L, 6L);
            closed.mirrorState(WorkItemChange.STATE_CLOSED, WorkItemChange.CI_SUCCESS, false, 0);
            WorkItemChange dependent = depending(2L, 7L, 1L);

            MergePlan plan = plan(List.of(closed, dependent), CLEARED);

            assertThat(plan.gateOf(1L)).isEqualTo(MergeGate.CLOSED);
            assertThat(plan.gateOf(2L)).isEqualTo(MergeGate.DEPENDENCY_UNMET);
            assertThat(plan.order()).isEmpty();
        }

        @Test
        @DisplayName("závislosť mimo tejto množiny sa nedá overiť a tvári sa to otvorene")
        void dependencyOutsideTheSetIsUnmet() {
            WorkItemChange dependent = depending(2L, 7L, 999L);

            MergePlan plan = plan(List.of(dependent), CLEARED);

            assertThat(plan.gateOf(2L)).isEqualTo(MergeGate.DEPENDENCY_UNMET);
            assertThat(plan.order()).isEmpty();
        }

        @Test
        @DisplayName("cyklus závislostí je vlastná brána a nič v ňom nie je pripravené")
        void cycleIsItsOwnGateAndTerminates() {
            WorkItemChange a = depending(1L, 6L, 2L);
            WorkItemChange b = depending(2L, 7L, 3L);
            WorkItemChange c = depending(3L, 8L, 1L);

            MergePlan plan = plan(List.of(a, b, c), CLEARED);

            assertThat(plan.cycle()).containsExactlyInAnyOrder(1L, 2L, 3L);
            assertThat(plan.gateOf(1L)).isEqualTo(MergeGate.CYCLE);
            assertThat(plan.gateOf(2L)).isEqualTo(MergeGate.CYCLE);
            assertThat(plan.order())
                    .as("kalkulačka sa v cykle nesmie točiť donekonečna")
                    .isEmpty();
        }

        @Test
        @DisplayName("cyklus, ktorý narazí na zmeranú zmenu, cyklom nie je")
        void walkStopsAtMergedChange() {
            WorkItemChange merged = change(1L, 6L);
            merged.mirrorState(WorkItemChange.STATE_MERGED, WorkItemChange.CI_SUCCESS, false, 0);
            WorkItemChange a = depending(2L, 7L, 3L);
            WorkItemChange b = depending(3L, 8L, 1L);

            MergePlan plan = plan(List.of(merged, a, b), CLEARED);

            assertThat(plan.cycle()).isEmpty();
            assertThat(plan.order()).containsExactly(3L, 2L);
            assertThat(plan.mergeableNow()).containsExactly(3L);
        }
    }

    @Nested
    @DisplayName("slovvná zásoba verdiktov")
    class Verdicts {

        @Test
        @DisplayName("reťazec z komentára sa mapuje tolerantne a neznámy zlyhá doprava")
        void verdictMappingFailsClosed() {
            assertThat(ReviewVerdict.fromCommentValue("ok")).isEqualTo(ReviewVerdict.OK);
            assertThat(ReviewVerdict.fromCommentValue(" OK-WITH-NOTES ")).isEqualTo(ReviewVerdict.OK_WITH_NOTES);
            assertThat(ReviewVerdict.fromCommentValue("blocker")).isEqualTo(ReviewVerdict.BLOCKER);
            assertThat(ReviewVerdict.fromCommentValue(null)).isEqualTo(ReviewVerdict.NONE);
            assertThat(ReviewVerdict.fromCommentValue("approved"))
                    .as("hodnota, ktorú backend neprečítal, nesmie byť to, čo pustí merge")
                    .isEqualTo(ReviewVerdict.NONE);
            assertThat(ReviewVerdict.NONE.isCleared()).isFalse();
            assertThat(ReviewVerdict.OK_WITH_NOTES.isCleared()).isTrue();
        }
    }
}
