package com.wiki4ai.util;

import com.wiki4ai.service.WorkItemCommentContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The tiny language of the WIKI4AI-238 automatic approval policy: two rule shapes,
 * two glob metacharacters, first match wins. What is NOT supported is as important
 * as what is — no regex, no escaping, no case folding — because a policy an agent
 * cannot read in one line is a policy that decides things nobody meant.
 */
@DisplayName("AutoApprovalPolicyGrammar (WIKI4AI-238)")
class AutoApprovalPolicyGrammarTest {

    @Nested
    @DisplayName("parse")
    class Parse {

        @Test
        void nullAndBlankAreTheEmptyPolicy() {
            assertThat(AutoApprovalPolicyGrammar.parse(null)).isEmpty();
            assertThat(AutoApprovalPolicyGrammar.parse("   ")).isEmpty();
        }

        @Test
        void oneRuleParsesToOutcomeAndGlob() {
            var rules = AutoApprovalPolicyGrammar.parse("allow:escalate sandbox*");
            assertThat(rules).hasSize(1);
            assertThat(rules.get(0).outcome()).isEqualTo(AutoApprovalPolicyGrammar.ALLOW);
            assertThat(rules.get(0).glob()).isEqualTo("escalate sandbox*");
            assertThat(rules.get(0).text()).isEqualTo("allow:escalate sandbox*");
        }

        @Test
        void rulesKeepTheirOrderAndWhitespaceIsTrimmed() {
            var rules = AutoApprovalPolicyGrammar.parse(" deny:rm* , allow:* ");
            assertThat(rules).extracting(AutoApprovalPolicyGrammar.Rule::text)
                    .containsExactly("deny:rm*", "allow:*");
        }

        @Test
        void anUnknownShapeIsRefusedWithTheOffendingToken() {
            assertThatThrownBy(() -> AutoApprovalPolicyGrammar.parse("always allow"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("'always allow'")
                    .hasMessageContaining("allow:<glob>");
        }

        @Test
        void aRuleWithoutAGlobIsRefused() {
            assertThatThrownBy(() -> AutoApprovalPolicyGrammar.parse("allow:"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void uppercaseOutcomeIsNotAShape() {
            assertThatThrownBy(() -> AutoApprovalPolicyGrammar.parse("ALLOW:*"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void theColumnLengthIsEnforcedAtParseTime() {
            String tooLong = "allow:" + "x".repeat(300);
            assertThatThrownBy(() -> AutoApprovalPolicyGrammar.parse(tooLong))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("255");
        }
    }

    @Nested
    @DisplayName("matching")
    class Matching {

        @Test
        void starMatchesAnyRunAndTheWholeCommandMustMatch() {
            var rules = AutoApprovalPolicyGrammar.parse("allow:escalate sandbox*");
            assertThat(AutoApprovalPolicyGrammar.firstMatch(rules,
                    "escalate sandbox to danger-full-access")).isPresent();
            // anchored end to end: without a leading wildcard the command must START
            // with the literal, and without a trailing one it must END there.
            assertThat(AutoApprovalPolicyGrammar.firstMatch(rules,
                    "please escalate sandbox")).isEmpty();
            var exact = AutoApprovalPolicyGrammar.parse("allow:git push");
            assertThat(AutoApprovalPolicyGrammar.firstMatch(exact, "git push")).isPresent();
            assertThat(AutoApprovalPolicyGrammar.firstMatch(exact, "git push --force")).isEmpty();
        }

        @Test
        void questionMatchesExactlyOneCharacter() {
            var rules = AutoApprovalPolicyGrammar.parse("allow:modprobe kvm?");
            assertThat(AutoApprovalPolicyGrammar.firstMatch(rules, "modprobe kvmm")).isPresent();
            assertThat(AutoApprovalPolicyGrammar.firstMatch(rules, "modprobe kvm")).isEmpty();
            assertThat(AutoApprovalPolicyGrammar.firstMatch(rules, "modprobe kvmxyz")).isEmpty();
        }

        @Test
        void globMetacharactersOutsideStarAndQuestionAreLiterals() {
            // a command containing regex punctuation must not blow up or match broadly
            var rules = AutoApprovalPolicyGrammar.parse("allow:echo (hi) [a-z] a.*b");
            assertThat(AutoApprovalPolicyGrammar.firstMatch(rules, "echo (hi) [a-z] a.*b"))
                    .isPresent();
            assertThat(AutoApprovalPolicyGrammar.firstMatch(rules, "echo (hi) qq aXb"))
                    .isEmpty();
        }

        @Test
        void matchingIsCaseSensitive() {
            var rules = AutoApprovalPolicyGrammar.parse("allow:Escalate*");
            assertThat(AutoApprovalPolicyGrammar.firstMatch(rules, "escalate sandbox"))
                    .isEmpty();
        }

        @Test
        void firstMatchWinsSoExceptionsGoBeforeBroadRules() {
            var rules = AutoApprovalPolicyGrammar.parse("deny:rm *, allow:*");
            var rm = AutoApprovalPolicyGrammar.firstMatch(rules, "rm -rf /tmp/x");
            assertThat(rm).isPresent();
            assertThat(rm.get().outcome()).isEqualTo(AutoApprovalPolicyGrammar.DENY);
            var other = AutoApprovalPolicyGrammar.firstMatch(rules, "ls -l");
            assertThat(other).isPresent();
            assertThat(other.get().outcome()).isEqualTo(AutoApprovalPolicyGrammar.ALLOW);
        }

        @Test
        void aNullCommandMatchesNothing() {
            var rules = AutoApprovalPolicyGrammar.parse("allow:*");
            assertThat(AutoApprovalPolicyGrammar.firstMatch(rules, null)).isEmpty();
        }
    }

    @Nested
    @DisplayName("outcomes")
    class Outcomes {

        @Test
        void allowMapsToApprovedAndDenyToDenied() {
            var rules = AutoApprovalPolicyGrammar.parse("allow:a*, deny:b*");
            assertThat(AutoApprovalPolicyGrammar.outcomeOf(rules.get(0)))
                    .isEqualTo(WorkItemCommentContract.APPROVAL_OUTCOME_APPROVED);
            assertThat(AutoApprovalPolicyGrammar.outcomeOf(rules.get(1)))
                    .isEqualTo(WorkItemCommentContract.APPROVAL_OUTCOME_DENIED);
        }
    }
}
