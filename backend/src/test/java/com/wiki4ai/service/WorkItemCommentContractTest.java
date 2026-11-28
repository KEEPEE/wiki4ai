package com.wiki4ai.service;

import com.wiki4ai.exception.CommentContractException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests of {@link WorkItemCommentContract} — the one place the per-kind payload
 * contracts of WIKI4AI-149 live.
 * <p>
 * No Spring here on purpose. The contract is a table and a loop over it; testing it
 * without a database, a controller or a credential is what makes it possible to assert
 * every kind against every rule, including the rules the HTTP tests reach only one at a
 * time. The HTTP behaviour on top of it — 422 versus 400 — is asserted in
 * {@code WorkItemCommentIntegrationTest}.
 */
@DisplayName("WorkItemCommentContract: the per-kind payload contracts (WIKI4AI-149)")
class WorkItemCommentContractTest {

    private static Map<String, Object> payload(Object... keyValues) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    private static void assertViolates(String kind, Map<String, Object> payload, String... expectedFragments) {
        assertThatThrownBy(() -> WorkItemCommentContract.validate(kind, payload))
                .isInstanceOf(CommentContractException.class)
                .satisfies(error -> {
                    CommentContractException contractError = (CommentContractException) error;
                    assertThat(contractError.getKind()).isEqualTo(kind);
                    assertThat(contractError.getViolations())
                            .containsAll(List.of(expectedFragments));
                });
    }

    @Nested
    @DisplayName("the review kind (WIKI4AI-230)")
    class Review {


        @Test
        @DisplayName("change_id is optional, and when present it is a positive number")
        void changeIdIsOptionalButTyped() {
            // Optional is the whole point: a review of the item as a whole stays legal,
            // so this field cannot be added as a required one without breaking every
            // review comment written until now.
            assertThatCode(() -> WorkItemCommentContract.validate("review", payload("verdict", "ok")))
                    .doesNotThrowAnyException();

            // A quoted number is a different type, and the thing it names is an id.
            assertThatThrownBy(() -> WorkItemCommentContract.validate("review",
                    payload("verdict", "ok", "change_id", "12")))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("change_id");

            assertThatThrownBy(() -> WorkItemCommentContract.validate("review",
                    payload("verdict", "ok", "change_id", 0)))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("positive");
        }

        @Test
        @DisplayName("verdict is required")
        void verdictIsRequired() {
            assertThatThrownBy(() -> WorkItemCommentContract.validate("review", null))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("'verdict' is required");
        }

        @Test
        @DisplayName("a verdict outside the three is named together with the three")
        void unknownVerdictNamesTheAllowedOnes() {
            // The error is the documentation: a caller that invents a verdict has to
            // learn the real vocabulary from the response, not from the source.
            assertThatThrownBy(() -> WorkItemCommentContract.validate(
                    "review", Map.of("verdict", "looks good to me")))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("must be one of: ok, ok-with-notes, blocker");
        }

        @Test
        @DisplayName("all three verdicts are accepted")
        void everyVerdictIsAccepted() {
            for (String verdict : WorkItemCommentContract.REVIEW_VERDICTS) {
                WorkItemCommentContract.validate("review", Map.of("verdict", verdict));
            }
        }

        @Test
        @DisplayName("a verdict that is not a string is a contract break")
        void nonStringVerdictIsRejected() {
            assertThatThrownBy(() -> WorkItemCommentContract.validate(
                    "review", Map.of("verdict", true)))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("'verdict' must be one of");
        }
    }

    @Nested
    @DisplayName("the question kind (WIKI4AI-246)")
    class Question {

        @Test
        @DisplayName("a question without a time and a fallback cannot be filed")
        void timeAndFallbackAreRequired() {
            // This is the whole point of the kind. The acceptance criterion says an
            // agent never waits forever, and a kind that can exist without a deadline
            // and without an answer to fall back on cannot honour it.
            assertThatThrownBy(() -> WorkItemCommentContract.validate("question", payload(
                    "blocking", true)))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("'deadline' is required")
                    .hasMessageContaining("'default_if_no_answer' is required");
        }

        @Test
        @DisplayName("a deadline is parsed, not admired")
        void deadlineAcceptsTheShapesHumansWrite() {
            for (String deadline : List.of("2026-11-25",
                    "2026-11-25T17:00:00+01:00",
                    "2026-11-25T16:00:00Z")) {
                WorkItemCommentContract.validate("question", payload(
                        "blocking", false, "deadline", deadline,
                        "default_if_no_answer", "proceed with the smaller option"));
            }
        }

        @Test
        @DisplayName("'Friday' is not a deadline")
        void vagueDeadlineIsRejected() {
            assertThatThrownBy(() -> WorkItemCommentContract.validate("question", payload(
                    "blocking", true, "deadline", "Friday",
                    "default_if_no_answer", "proceed")))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("must be an ISO 8601 date or date-time");
        }

        @Test
        @DisplayName("blocking is a flag, so a string is not a flag")
        void blockingMustBeBoolean() {
            assertThatThrownBy(() -> WorkItemCommentContract.validate("question", payload(
                    "blocking", "true", "deadline", "2026-11-25",
                    "default_if_no_answer", "proceed")))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("'blocking' must be true or false");
        }

        @Test
        @DisplayName("a recommendation nobody offered is rejected")
        void recommendedMustBeOneOfTheOptions() {
            assertThatThrownBy(() -> WorkItemCommentContract.validate("question", payload(
                    "blocking", false, "deadline", "2026-11-25",
                    "default_if_no_answer", "proceed",
                    "recommended", "merge the stack")))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("needs 'options' to choose from");

            assertThatThrownBy(() -> WorkItemCommentContract.validate("question", payload(
                    "blocking", false, "deadline", "2026-11-25",
                    "default_if_no_answer", "proceed",
                    "options", List.of("merge bottom-up", "wait for the pipeline"),
                    "recommended", "start a new stack")))
                    .isInstanceOf(CommentContractException.class)
                    .hasMessageContaining("'recommended' must be one of the options");
        }

        @Test
        @DisplayName("an open question with no options is still a question")
        void optionsAreOptional() {
            WorkItemCommentContract.validate("question", payload(
                    "blocking", true, "deadline", "2026-11-25",
                    "default_if_no_answer", "keep the current behaviour"));
        }
    }

    @Nested
    @DisplayName("the approval_request kind (WIKI4AI-240)")
    class ApprovalRequest {

        @Test
        @DisplayName("host, command, reason, risk, rollback, verification — all six, all text")
        void sixRequiredTextFields() {
            assertThat(WorkItemCommentContract.requiredFields("approval_request"))
                    .extracting(WorkItemCommentContract.Field::name)
                    .containsExactly("host", "command", "reason", "risk", "rollback", "verification");
            assertThat(WorkItemCommentContract.requiredFields("approval_request"))
                    .extracting(WorkItemCommentContract.Field::type)
                    .containsOnly(WorkItemCommentContract.FieldType.TEXT);
        }

        @Test
        @DisplayName("patch is optional — 'príkaz alebo patch': command always says how, patch may carry what")
        void patchIsOptionalButTyped() {
            assertThatCode(() -> WorkItemCommentContract.validate("approval_request",
                    completePayloadOf("approval_request")))
                    .doesNotThrowAnyException();

            Map<String, Object> withPatch = completePayloadOf("approval_request");
            withPatch.put("patch", "diff -u a/etc/udev/rules.d/99-kvm.rules ...");
            assertThatCode(() -> WorkItemCommentContract.validate("approval_request", withPatch))
                    .doesNotThrowAnyException();

            Map<String, Object> patchAsNumber = completePayloadOf("approval_request");
            patchAsNumber.put("patch", 42);
            assertViolates("approval_request", patchAsNumber, "'patch' must be a non-empty text");
        }

        @Test
        @DisplayName("a missing rollback is a contract break — a rollback nobody wrote down is no rollback")
        void missingRollbackIsAViolation() {
            Map<String, Object> payload = completePayloadOf("approval_request");
            payload.remove("rollback");
            assertViolates("approval_request", payload, "'rollback' is required");
        }

        @Test
        @DisplayName("deadline is optional and typed (WIKI4AI-238, D-100): absent means no explicit deadline")
        void deadlineIsOptionalButTyped() {
            // Absent: the request validates and behaves exactly as !88 shipped it.
            assertThatCode(() -> WorkItemCommentContract.validate("approval_request",
                    completePayloadOf("approval_request")))
                    .doesNotThrowAnyException();

            // Present in any of the three shapes the question deadline accepts —
            // one key, one parser, one meaning.
            for (String shape : List.of("2026-11-25", "2026-11-25T18:00:00+01:00",
                    "2026-11-25T17:00:00Z")) {
                Map<String, Object> withDeadline = completePayloadOf("approval_request");
                withDeadline.put("deadline", shape);
                assertThatCode(() -> WorkItemCommentContract.validate("approval_request", withDeadline))
                        .as("deadline shape '%s'", shape)
                        .doesNotThrowAnyException();
            }

            Map<String, Object> badDeadline = completePayloadOf("approval_request");
            badDeadline.put("deadline", "okolo tretej");
            assertViolates("approval_request", badDeadline,
                    "'deadline' must be an ISO 8601 date or date-time");
        }
    }

    @Nested
    @DisplayName("the vocabulary")
    class Vocabulary {

        @Test
        @DisplayName("exactly the nine kinds exist (230 added review, 246 added question, 240 added approval_request)")
        void exactlyNineKinds() {
            // WIKI4AI-230: 'review' is additive — the six kinds that existed before
            // keep their names and their contracts unchanged. WIKI4AI-246 adds
            // 'question' the same way and WIKI4AI-240 adds 'approval_request' the
            // same way. This test is the lock on the vocabulary, so it moves when
            // the vocabulary does, on purpose.
            assertThat(WorkItemCommentContract.kinds())
                    .containsExactlyInAnyOrder(
                            "status", "note", "result", "blocker", "handoff", "decision", "review",
                            "question", "approval_request");
        }

        @Test
        @DisplayName("an unknown kind is not a kind")
        void unknownKindIsUnknown() {
            assertThat(WorkItemCommentContract.isKnownKind("progress")).isFalse();
            assertThat(WorkItemCommentContract.isKnownKind("RESULT")).isFalse();
            assertThat(WorkItemCommentContract.isKnownKind(null)).isFalse();
        }

        @Test
        @DisplayName("status and note require no field at all")
        void statusAndNoteHaveNoRequiredFields() {
            assertThat(WorkItemCommentContract.requiredFields("status")).isEmpty();
            assertThat(WorkItemCommentContract.requiredFields("note")).isEmpty();
        }
    }

    @Nested
    @DisplayName("the required fields per kind")
    class RequiredFields {

        @Test
        @DisplayName("result: where, next, artifacts (artifacts is an array)")
        void resultContract() {
            assertThat(WorkItemCommentContract.requiredFields("result"))
                    .extracting(WorkItemCommentContract.Field::name)
                    .containsExactly("where", "next", "artifacts");
            assertThat(WorkItemCommentContract.requiredFields("result"))
                    .filteredOn(field -> field.name().equals("artifacts"))
                    .extracting(WorkItemCommentContract.Field::type)
                    .containsExactly(WorkItemCommentContract.FieldType.ARRAY);
        }

        @Test
        @DisplayName("blocker: blocking, needs_human (needs_human is a boolean)")
        void blockerContract() {
            assertThat(WorkItemCommentContract.requiredFields("blocker"))
                    .extracting(WorkItemCommentContract.Field::name)
                    .containsExactly("blocking", "needs_human");
            assertThat(WorkItemCommentContract.requiredFields("blocker"))
                    .filteredOn(field -> field.name().equals("needs_human"))
                    .extracting(WorkItemCommentContract.Field::type)
                    .containsExactly(WorkItemCommentContract.FieldType.BOOLEAN);
        }

        @Test
        @DisplayName("handoff: to_handle (a handle), context")
        void handoffContract() {
            assertThat(WorkItemCommentContract.requiredFields("handoff"))
                    .extracting(WorkItemCommentContract.Field::name)
                    .containsExactly("to_handle", "context");
            assertThat(WorkItemCommentContract.HANDOFF_TARGET_FIELD).isEqualTo("to_handle");
        }

        @Test
        @DisplayName("decision: what, why, applies_to")
        void decisionContract() {
            assertThat(WorkItemCommentContract.requiredFields("decision"))
                    .extracting(WorkItemCommentContract.Field::name)
                    .containsExactly("what", "why", "applies_to");
        }
    }

    @Nested
    @DisplayName("violations")
    class Violations {

        @ParameterizedTest(name = "{0} without ''{1}'' → 422")
        @CsvSource({
                "result, where",
                "result, next",
                "result, artifacts",
                "blocker, blocking",
                "blocker, needs_human",
                "handoff, to_handle",
                "handoff, context",
                "decision, what",
                "decision, why",
                "decision, applies_to",
                "approval_request, host",
                "approval_request, command",
                "approval_request, reason",
                "approval_request, risk",
                "approval_request, rollback",
                "approval_request, verification",
        })
        @DisplayName("every required field of every kind is required")
        void everyRequiredFieldIsRequired(String kind, String field) {
            Map<String, Object> payload = completePayloadOf(kind);
            payload.remove(field);

            assertViolates(kind, payload, "'" + field + "' is required");
        }

        @ParameterizedTest(name = "{0} with no payload at all → 422")
        @ValueSource(strings = {"result", "blocker", "handoff", "decision", "approval_request"})
        @DisplayName("a kind with required fields and no payload is a violation, not a default")
        void missingPayloadIsAViolation(String kind) {
            assertThatThrownBy(() -> WorkItemCommentContract.validate(kind, null))
                    .isInstanceOf(CommentContractException.class)
                    .satisfies(error -> assertThat(((CommentContractException) error).getViolations())
                            .hasSize(WorkItemCommentContract.requiredFields(kind).size()));
        }

        @ParameterizedTest(name = "{0} with an explicit null for ''{1}'' → 422")
        @CsvSource({
                "result, where",
                "blocker, needs_human",
                "handoff, to_handle",
                "decision, applies_to",
        })
        @DisplayName("an explicit null is the same failure as an absent key")
        void explicitNullIsAbsent(String kind, String field) {
            Map<String, Object> payload = completePayloadOf(kind);
            payload.put(field, null);

            assertViolates(kind, payload, "'" + field + "' is required");
        }

        @ParameterizedTest(name = "artifacts = \"{0}\" → 422")
        @ValueSource(strings = {"commit abc", "true", " "} )
        @DisplayName("artifacts as a string is a contract break")
        void artifactsAsStringIsAViolation(String value) {
            Map<String, Object> payload = completePayloadOf("result");
            payload.put("artifacts", value);

            assertViolates("result", payload, "'artifacts' must be an array");
        }

        @ParameterizedTest(name = "artifacts = {0} → 422")
        @ValueSource(ints = {7, 0})
        @DisplayName("artifacts as a number is a contract break")
        void artifactsAsNumberIsAViolation(int value) {
            Map<String, Object> payload = completePayloadOf("result");
            payload.put("artifacts", value);

            assertViolates("result", payload, "'artifacts' must be an array");
        }

        @Test
        @DisplayName("artifacts as a boolean → 422")
        void artifactsAsBooleanIsAViolation() {
            Map<String, Object> payload = completePayloadOf("result");
            payload.put("artifacts", true);

            assertViolates("result", payload, "'artifacts' must be an array");
        }

        @ParameterizedTest(name = "needs_human = \"{0}\" → 422")
        @ValueSource(strings = {"true", "false", "yes"})
        @DisplayName("needs_human as a string is a contract break: \"true\" is not a flag")
        void needsHumanAsStringIsAViolation(String value) {
            Map<String, Object> payload = completePayloadOf("blocker");
            payload.put("needs_human", value);

            assertViolates("blocker", payload, "'needs_human' must be true or false");
        }

        @ParameterizedTest(name = "needs_human = {0} → 422")
        @ValueSource(ints = {1, 0})
        @DisplayName("needs_human as a number is a contract break")
        void needsHumanAsNumberIsAViolation(int value) {
            Map<String, Object> payload = completePayloadOf("blocker");
            payload.put("needs_human", value);

            assertViolates("blocker", payload, "'needs_human' must be true or false");
        }

        @ParameterizedTest(name = "{0} with ''{1}'' = \"   \" → 422")
        @CsvSource({
                "result, where",
                "blocker, blocking",
                "handoff, context",
                "decision, what",
        })
        @DisplayName("a blank text is not an answer")
        void blankTextIsAViolation(String kind, String field) {
            Map<String, Object> payload = completePayloadOf(kind);
            payload.put(field, "   ");

            assertViolates(kind, payload, "'" + field + "' must be a non-empty text");
        }

        @Test
        @DisplayName("every violation of one kind is reported together")
        void allViolationsTogether() {
            assertThatThrownBy(() -> WorkItemCommentContract.validate("decision", payload()))
                    .isInstanceOf(CommentContractException.class)
                    .satisfies(error -> assertThat(((CommentContractException) error).getViolations())
                            .containsExactly("'what' is required", "'why' is required",
                                    "'applies_to' is required"));
        }
    }

    @Nested
    @DisplayName("what the contract does not require")
    class WhatIsAllowed {

        @ParameterizedTest(name = "{0} with a complete payload → accepted")
        @ValueSource(strings = {"result", "blocker", "handoff", "decision"})
        @DisplayName("a payload that fills the required fields is accepted")
        void completePayloadIsAccepted(String kind) {
            assertThatCode(() -> WorkItemCommentContract.validate(kind, completePayloadOf(kind)))
                    .doesNotThrowAnyException();
        }

        @ParameterizedTest(name = "{0} with no payload → accepted")
        @ValueSource(strings = {"status", "note"})
        @DisplayName("status and note need nothing")
        void statusAndNoteNeedNoPayload(String kind) {
            assertThatCode(() -> WorkItemCommentContract.validate(kind, null)).doesNotThrowAnyException();
            assertThatCode(() -> WorkItemCommentContract.validate(kind, payload())).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("unknown keys are allowed: the contract is a minimum, not a closed schema")
        void unknownKeysAreAllowed() {
            Map<String, Object> payload = completePayloadOf("result");
            payload.put("durationMinutes", 42);
            payload.put("confidence", "high");
            payload.put("notes", Map.of("nested", "value"));

            assertThatCode(() -> WorkItemCommentContract.validate("result", payload))
                    .as("nothing in SPEC closes these payloads, and refusing an unknown key would"
                            + " break a newer agent sending a useful field to an older server")
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("WIKI4AI-229: a decision may carry supersedes_decision_id — the contract stays a minimum")
        void decisionCarriesTheRegisterKey() {
            Map<String, Object> payload = completePayloadOf("decision");
            payload.put("supersedes_decision_id", 577L);

            assertThatCode(() -> WorkItemCommentContract.validate("decision", payload))
                    .as("the register's 'nahrádza' rides the open payload contract, exactly like"
                            + " supersedes_comment_id (WIKI4AI-243) rode it before — the extra rules"
                            + " for the key are the service's, not the contract table's")
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("an empty array satisfies an array requirement")
        void emptyArrayIsAnArray() {
            Map<String, Object> payload = completePayloadOf("result");
            payload.put("artifacts", List.of());

            assertThatCode(() -> WorkItemCommentContract.validate("result", payload)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("needs_human false is a valid answer")
        void needsHumanFalseIsValid() {
            Map<String, Object> payload = completePayloadOf("blocker");
            payload.put("needs_human", false);

            assertThatCode(() -> WorkItemCommentContract.validate("blocker", payload)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("element types inside an array are the author's, not the contract's")
        void arrayElementsAreNotConstrained() {
            Map<String, Object> payload = completePayloadOf("result");
            payload.put("artifacts", List.of(1, "path", Map.of("k", "v")));

            assertThatCode(() -> WorkItemCommentContract.validate("result", payload)).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("status and note may carry a payload anyway")
        void kindsWithoutRequirementsMayStillCarryPayload() {
            assertThatCode(() -> WorkItemCommentContract.validate("note", payload("mood", "cautious")))
                    .doesNotThrowAnyException();
        }
    }

    @Nested
    @DisplayName("the checkpoint block of a handoff (WIKI4AI-226)")
    class Checkpoint {

        private Map<String, Object> completeCheckpoint() {
            return payload("goal", "ship WIKI4AI-226",
                    "done", List.of("contract edit", "resume endpoint"),
                    "remaining", List.of("MCP tools", "snapshots"),
                    "next", "implement checkpoint_save in mcp_server.py");
        }

        @Test
        @DisplayName("a handoff WITHOUT the block is exactly the old handoff (D-85 regression)")
        void handoffWithoutCheckpointIsUnchanged() {
            assertThatCode(() -> WorkItemCommentContract.validate("handoff",
                    payload("to_handle", "wic-agent", "context", "plain handoff")))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("an incomplete checkpoint is a 422 naming every missing field")
        void incompleteCheckpointNamesMissingFields() {
            assertViolates("handoff",
                    payload("to_handle", "wic-agent", "context", "resume me",
                            "checkpoint", payload("goal", "half a state",
                                    "done", List.of("one thing"))),
                    "'checkpoint.remaining' is required", "'checkpoint.next' is required");
        }

        @Test
        @DisplayName("a complete checkpoint passes beside the handoff's own contract")
        void completeCheckpointIsValid() {
            assertThatCode(() -> WorkItemCommentContract.validate("handoff",
                    payload("to_handle", "wic-agent", "context", "checkpoint handoff",
                            "checkpoint", completeCheckpoint())))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("checkpoint must be an object, not a string or a list")
        void checkpointBlockMustBeAnObject() {
            assertViolates("handoff",
                    payload("to_handle", "wic-agent", "context", "x",
                            "checkpoint", "just prose"),
                    "'checkpoint' must be an object with the fields goal, done, remaining, next");
        }

        @Test
        @DisplayName("typed optional fields are typed only when present")
        void optionalCheckpointFieldsAreTypedWhenPresent() {
            Map<String, Object> checkpoint = completeCheckpoint();
            checkpoint.put("in_progress", List.of("wiki4ai-226-checkpoint branch, MR !99"));
            checkpoint.put("doc_links", List.of("docs/coordination.md"));
            assertThatCode(() -> WorkItemCommentContract.validate("handoff",
                    payload("to_handle", "wic-agent", "context", "x", "checkpoint", checkpoint)))
                    .doesNotThrowAnyException();

            checkpoint.put("binding_rules", "D-85");   // a string where an array is promised
            assertViolates("handoff",
                    payload("to_handle", "wic-agent", "context", "x", "checkpoint", checkpoint),
                    "'checkpoint.binding_rules' must be an array");
        }

        @Test
        @DisplayName("the block's violations are collected with the kind's own ones")
        void blockViolationsJoinTheKindsOwnViolations() {
            // One response names everything: the handoff's missing context AND the
            // checkpoint's missing remaining — the caller fixes one request, not two.
            assertViolates("handoff",
                    payload("to_handle", "wic-agent",
                            "checkpoint", payload("goal", "g", "done", List.of())),
                    "'context' is required", "'checkpoint.remaining' is required",
                    "'checkpoint.next' is required");
        }

        @Test
        @DisplayName("the block belongs to handoff — other kinds keep their free payloads")
        void otherKindsAreNotCheckpointValidated() {
            // A 'note' carrying a 'checkpoint'-shaped key is prose the contract never
            // promised to type; typing it would change what a note is (D-85).
            assertThatCode(() -> WorkItemCommentContract.validate("note",
                    payload("checkpoint", payload("goal", "untyped here"))))
                    .doesNotThrowAnyException();
        }
    }

    /** A payload that satisfies the whole contract of {@code kind}. */
    private static Map<String, Object> completePayloadOf(String kind) {
        return switch (kind) {
            case "result" -> payload("where", "main@dcd51ad", "next", "review",
                    "artifacts", List.of("backend/src/main/java/com/wiki4ai/model/WorkItemComment.java"));
            case "blocker" -> payload("blocking", "no access to the registry", "needs_human", true);
            case "handoff" -> payload("to_handle", "wic-stranger-agent", "context", "needs the frontend part");
            case "decision" -> payload("what", "H2 for tests", "why", "speed", "applies_to", "backend tests");
            case "question" -> payload("blocking", true, "deadline", "2026-11-25",
                    "default_if_no_answer", "proceed with the smaller change");
            case "approval_request" -> payload(
                    "host", "gpu-box-01 (192.0.2.219)",
                    "command", "modprobe kvm && modprobe kvm_amd (credential: vault entry 74)",
                    "reason", "runner needs /dev/kvm for the Android emulator job",
                    "risk", "a wrong module name fails the modprobe and changes nothing",
                    "rollback", "rmmod kvm_amd; revert the udev rule added by the command",
                    "verification", "ls -l /dev/kvm exists and the emulator job's smoke test passes");
            default -> payload();
        };
    }
}