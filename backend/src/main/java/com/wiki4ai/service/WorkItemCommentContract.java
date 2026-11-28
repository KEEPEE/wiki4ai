package com.wiki4ai.service;

import com.wiki4ai.exception.CommentContractException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <h2>THE contract of a work item comment (WIKI4AI-149)</h2>
 * Every rule a comment's {@code payload} has to satisfy, for every {@code kind}, in
 * one table and one method. This class is deliberately the only place in the
 * application that knows them: a contract spread across a service, a controller and a
 * DTO is a contract whose copies drift, and the AC of WIKI4AI-149 is a list of
 * per-kind field rules, which is exactly the shape of a table.
 *
 * <pre>
 *   kind      required payload fields
 *   ────────  ─────────────────────────────────────────────────────────────
 *   status    (none)
 *   note      (none)
 *   result    where: text   next: text   artifacts: ARRAY
 *   blocker   blocking: text   needs_human: BOOLEAN
 *   handoff   to_handle: HANDLE   context: text
 *   decision  what: text   why: text   applies_to: text
 *   review    verdict: VERDICT   (optional change_id: NUMBER)
 *   question  blocking: BOOLEAN   deadline: DATE_TIME   default_if_no_answer: text
 *   approval_request  host, command, reason, risk, rollback, verification (all text)
 * </pre>
 *
 * <h2>Enforced by the server, in code, not in a prompt</h2>
 * The point of WIKI4AI-149 is that these shapes are a guarantee a reader of a comment
 * can rely on. A prompt asking agents to send the right fields produces comments that
 * usually have them; this produces comments that have them, because a comment that
 * does not is never written. There is no JSON Schema library in this project and none
 * is added — the rules are ten lines of Java against the {@code Map} Jackson already
 * built. Nor is any of it in the database: V22 stores the payload as TEXT and adds no
 * CHECK on {@code kind}, exactly as V21 did for {@code work_item_events.event}
 * (SPEC rule 7 — business rules live in the service layer).
 *
 * <h2>What a violation costs</h2>
 * Every rule here is a violation of a contract the request could have satisfied, so
 * every one of them is a {@link CommentContractException}, which
 * {@code GlobalExceptionHandler} maps to <b>422</b>. A missing {@code body} or an
 * unknown {@code kind} is not a contract violation — it is a malformed request — and
 * {@code WorkItemCommentService} answers those with 400 before this class is reached.
 *
 * <h2>Unknown keys are allowed</h2>
 * A payload may carry keys this table does not list, and they are kept. The contract
 * is a <b>minimum</b>, not a closed schema: {@code result} has to say where, next and
 * what it produced, and nothing says it may not also say how long it took or which
 * commit it landed in. Rejecting an unknown key would turn a minimum into a closed
 * schema the SPEC never declared, and it would break forward compatibility — a newer
 * agent adding a useful field would be refused by an older server. Strictness here is
 * only worth having about the fields a reader is guaranteed to find.
 *
 * <h2>What is not checked</h2>
 * Element types inside an array, and the content of a text field. The contract names
 * the fields a reader may rely on and the shape each one has to have; the values
 * inside them are the author's.
 */
public final class WorkItemCommentContract {

    // The nine kinds. Mirrors the KIND_* constants of WorkItemComment; kept here as
    // keys of the contract table so the table is the thing that decides which kinds
    // exist at all.
    public static final String KIND_STATUS = "status";
    public static final String KIND_NOTE = "note";
    public static final String KIND_RESULT = "result";
    public static final String KIND_BLOCKER = "blocker";
    public static final String KIND_HANDOFF = "handoff";
    public static final String KIND_DECISION = "decision";
    public static final String KIND_REVIEW = "review";

        /**
         * A question with a deadline and a stated fallback. WIKI4AI-246: before this kind a
         * question was free text beginning with a magic word, so nobody could tell what was
         * still waiting or who it blocked.
         */
        public static final String KIND_QUESTION = "question";

    /**
     * WIKI4AI-240: a structured request for a change on the host machine. The card's
     * context is concrete — M2 and M3 needed /dev/kvm enabled on the .219 runner and
     * sent it as free-text blocker comments, so the owner approved outside the system
     * and the audit was whoever remembers the chat. A request that has to name its
     * host, its command, its reason, its risk, its rollback and its verification is a
     * request a human can decide from the record alone, and a decision recorded as a
     * {@code decision} comment (see {@link #APPROVAL_REQUEST_FIELD}) is an audit of who
     * approved what and when.
     *
     * <p>All six fields are required text on purpose: a rollback nobody wrote down is a
     * rollback nobody has, and the AC of the card is the audit, which only works when
     * every field the decision needs is a field of the record. The card says „príkaz
     * alebo patch“: {@code command} is the instruction for the host and is always
     * required — even a patch has to say how it is applied — while {@code patch} is the
     * optional field that carries the patch itself or a reference to it.
     *
     * <p><b>Secrets do not belong in any of these fields.</b> The payload is plaintext
     * JSON in an audit table; a command that needs a credential references it by an
     * out-of-band identifier (a vault entry id), never by value. This is stated in the
     * field's documentation rather than enforced by a scanner — no scanner reliably
     * tells a secret from a password-shaped string, and a false refusal would block
     * legitimate commands while giving false comfort.
     */
    public static final String KIND_APPROVAL_REQUEST = "approval_request";

    /**
     * The one sentence that enumerates the kinds, built from the same {@code KIND_*}
     * constants the contract table is keyed by. Every user-facing text that has to
     * list the kinds ({@code @Schema}, {@code @Operation}, {@code @Parameter})
     * references this constant instead of repeating the list by hand: a hand-copied
     * list drifts from the table the moment a kind is added, and a text that lies
     * about the allowed values makes the client's 400 look like the API's fault
     * („veď to bolo v dokumentácii“). A compile-time constant expression, which is
     * what an annotation value needs; {@code CommentKindTextGuardTest} fails when
     * this sentence and {@link #kinds()} ever disagree, in either direction.
     */
    public static final String KIND_LIST_DESCRIPTION =
            KIND_STATUS + " | " + KIND_NOTE + " | " + KIND_RESULT + " | " + KIND_BLOCKER + " | "
                    + KIND_HANDOFF + " | " + KIND_DECISION + " | " + KIND_REVIEW + " | "
                    + KIND_QUESTION + " | " + KIND_APPROVAL_REQUEST;

    /**
     * WIKI4AI-240: the payload key a {@code decision} comment carries to name the
     * {@code approval_request} comment it answers. Same convention as
     * {@code supersedes_comment_id} (WIKI4AI-243), {@code retracts_comment_id}
     * (WIKI4AI-217) and {@code supersedes_decision_id} (WIKI4AI-229): a payload key,
     * not a column, derived at read time, no migration. The decision is an ordinary
     * {@code decision} comment, which is what makes it visible in the decision register
     * of WIKI4AI-229 — the card's acceptance asks for exactly that.
     *
     * <p>Like {@code retracts_comment_id}, this key is <b>not caller-writable</b> on
     * {@code POST .../comments}: it is written exclusively by the Approve/Deny door
     * ({@code WorkItemCommentService.decideApproval}), which enforces that the decider
     * is a human actor and not the author of the request. A hand-written key would let
     * an agent approve its own request.
     */
    public static final String APPROVAL_REQUEST_FIELD = "approval_request_comment_id";

    /**
     * WIKI4AI-240: the outcome a decision records for an approval request. Enumerated,
     * not free text — the derived {@code approvalStatus} of the request filters on it,
     * and a status that is sometimes {@code "approved"} and sometimes {@code "yes go
     * ahead"} cannot be filtered at all.
     */
    public static final String APPROVAL_OUTCOME_FIELD = "approval_outcome";
    public static final String APPROVAL_OUTCOME_APPROVED = "approved";
    public static final String APPROVAL_OUTCOME_DENIED = "denied";

    /**
     * The payload field whose value has to name a real actor. Its shape is checked
     * here; the extra rules — that the handle must belong to an existing actor whose
     * status is {@code active}, <b>and</b> that that actor must be a member of the
     * project the item lives in (WIKI4AI-174) — need the actor registry and the project
     * membership table, so they are the rules of this contract the service enforces
     * ({@code WorkItemCommentService.requireHandoffTarget}), and they are named here so
     * that the whole contract is still readable from this file. A handoff to an
     * actor who does not exist is the kind of mistake that is otherwise invisible
     * forever: the comment is written, the item sits, nobody comes. A handoff to an
     * actor who exists, is active, and has no role in this project is the same mistake
     * one step later — the comment is written, the item sits, and the actor's inbox
     * never carries the project it is scoped to.
     */
    public static final String HANDOFF_TARGET_FIELD = "to_handle";

    /**
     * WIKI4AI-230: the field that carries the verdict of a review.
     *
     * <p>The verdict is an enumerated value and not free text on purpose: the whole
     * point of recording a review as a comment kind is that a later reader — and the
     * merge workflow of WIKI4AI-230 — can answer "did anyone actually approve this,
     * and with what weight?" without parsing prose. A free-text verdict is a comment
     * that has to be read by a human to be useful, which is what a comment body
     * already is.
     *
     * <p>{@code ok-with-notes} exists because the honest middle case is real: work
     * that may merge with follow-ups. Without it, reviewers press "ok" on work they
     * had reservations about, and the record says something that is not true.
     */
    public static final String REVIEW_VERDICT_FIELD = "verdict";

    /**
     * WIKI4AI-230 part 5b: which change a verdict belongs to. <b>Optional</b> —
     * reviewing a work item as a whole is a legitimate thing to write, and making this
     * required would turn every existing review comment into a contract break.
     *
     * <p>Without it the merge gate cannot truthfully say "this change may merge": a
     * verdict written to the item would have to be guessed at, and a gate that guesses
     * tells an agent a change is approved when nothing approved it. That is why the
     * event constant ready_to_merge did not exist until now.
     */
    public static final String REVIEW_CHANGE_FIELD = "change_id";

    /**
     * WIKI4AI-245 — the three inbox-hygiene keys. Optional on <b>every</b> kind, and
     * typed here because this class is the one place that knows what a payload key means.
     * Absent means "valid indefinitely, superseding nothing" — the state every comment
     * written before this story is in.
     *
     * <p>They are deliberately not in {@link #OPTIONAL}: that map is keyed per kind and
     * its violations are contract breaks (422), while these keys belong to no kind at all
     * and a malformed one is a malformed request field — the same class of error as a
     * missing {@code body} or an unknown {@code kind}, answered with 400.
     * {@link #hygieneViolations(Map)} is therefore a separate, kind-independent check
     * called from the same place in {@code WorkItemCommentService.create}.
     *
     * <ul>
     *   <li>{@code expires_at} — ISO 8601 date or date-time; past it the row is not
     *   returned by an inbox read.</li>
     *   <li>{@code supersedes} — an array of comment ids this comment replaces.
     *     <p><b>Why two keys say this.</b> {@code supersedes_comment_id} came first
     *     (WIKI4AI-243): a <i>single</i> id, bound to one comment of the <i>same</i> work
     *     item, validated by {@code WorkItemCommentService.requireSupersedeTarget} and
     *     reported on the item's comment list as {@code supersededBy}. It is public API —
     *     documented on the comment endpoint, asserted by its own integration test, written
     *     by callers already — so this card neither renames it nor narrows it nor deprecates
     *     it. WIKI4AI-245 needed the same statement about several comments at once, which a
     *     single-id key cannot carry, so it added the array form beside the old key instead
     *     of overloading the old key's type.</p>
     *     <p>Two keys, one concept, so both doors ask one question of them: the read hides a
     *     row named by either ({@code ActorInboxService.hygieneOf}); the write demands of
     *     every id in this array exactly what it demands of the old key's id — an existing
     *     comment of this work item, or <b>422</b>
     *     ({@code WorkItemCommentService.requireCommentOfThisWorkItem}). What still differs
     *     is scope, not status: the old key additionally requires that its caller authored
     *     the target (403), and this array may name several targets. An author who reaches
     *     for the older key is not opting out of inbox hygiene.</p></li>
     *   <li>{@code resets_queue} — a boolean; true makes the comment a directive, so every
     *   older comment of the same author is superseded for the reader.</li>
     * </ul>
     */
    public static final String EXPIRES_AT_FIELD = "expires_at";
    public static final String SUPERSEDES_LIST_FIELD = "supersedes";
    public static final String RESETS_QUEUE_FIELD = "resets_queue";

    /**
     * WIKI4AI-226: the payload key that turns a {@code handoff} into a checkpoint — a
     * handoff whose structure is an object, not prose. The card's acceptance is that a
     * handoff is a first-class object (state, what was done, what remains, where to go
     * next) that any harness can resume from, and the only way to get that without a new
     * kind (the nine-kind locks stand) and without a migration (D-105) is a typed key
     * inside the existing {@code handoff} payload.
     *
     * <p><b>Optional, and that is what keeps D-85 whole.</b> A {@code handoff} without
     * this key is every handoff written before this story and behaves exactly as before:
     * the same contract ({@code to_handle}, {@code context}), the same reads, the same
     * inbox. The key is a <b>minimum</b> like the rest of the table — when present, the
     * four fields the card names are required and named in the 422 when missing; the
     * rest of the checkpoint's structure is typed only when present.
     *
     * <p>Required: {@code goal} (the state/target), {@code done} (array — what was
     * finished), {@code remaining} (array — what is left), {@code next} (text — where to
     * go next). Optional and typed: {@code in_progress}, {@code open_decisions},
     * {@code binding_rules}, {@code doc_links} (arrays). {@code remaining} is required
     * because the incident this card ends is a handoff that lost "what was still to do"
     * in prose; a checkpoint that cannot state it is not a checkpoint.
     */
    public static final String CHECKPOINT_FIELD = "checkpoint";
    public static final String CHECKPOINT_GOAL_FIELD = "goal";
    public static final String CHECKPOINT_DONE_FIELD = "done";
    public static final String CHECKPOINT_REMAINING_FIELD = "remaining";
    public static final String CHECKPOINT_NEXT_FIELD = "next";
    public static final String CHECKPOINT_IN_PROGRESS_FIELD = "in_progress";
    public static final String CHECKPOINT_OPEN_DECISIONS_FIELD = "open_decisions";
    public static final String CHECKPOINT_BINDING_RULES_FIELD = "binding_rules";
    public static final String CHECKPOINT_DOC_LINKS_FIELD = "doc_links";

    /** The required fields of a {@code checkpoint} block, in the order they are named. */
    private static final List<Field> CHECKPOINT_REQUIRED = List.of(
            new Field(CHECKPOINT_GOAL_FIELD, FieldType.TEXT),
            new Field(CHECKPOINT_DONE_FIELD, FieldType.ARRAY),
            new Field(CHECKPOINT_REMAINING_FIELD, FieldType.ARRAY),
            new Field(CHECKPOINT_NEXT_FIELD, FieldType.TEXT));

    /** The optional fields of a {@code checkpoint} block: present means typed. */
    private static final List<Field> CHECKPOINT_OPTIONAL = List.of(
            new Field(CHECKPOINT_IN_PROGRESS_FIELD, FieldType.ARRAY),
            new Field(CHECKPOINT_OPEN_DECISIONS_FIELD, FieldType.ARRAY),
            new Field(CHECKPOINT_BINDING_RULES_FIELD, FieldType.ARRAY),
            new Field(CHECKPOINT_DOC_LINKS_FIELD, FieldType.ARRAY));

    /** Payload fields of a {@code question} (WIKI4AI-246). */
        public static final String QUESTION_BLOCKING_FIELD = "blocking";
        public static final String QUESTION_DEADLINE_FIELD = "deadline";
        public static final String QUESTION_DEFAULT_FIELD = "default_if_no_answer";
        public static final String QUESTION_OPTIONS_FIELD = "options";
        public static final String QUESTION_RECOMMENDED_FIELD = "recommended";


    /** The three verdicts a review may carry. Order is the order shown in errors. */
    public static final String VERDICT_OK = "ok";
    public static final String VERDICT_OK_WITH_NOTES = "ok-with-notes";
    public static final String VERDICT_BLOCKER = "blocker";

    public static final List<String> REVIEW_VERDICTS = Collections.unmodifiableList(
            java.util.Arrays.asList(VERDICT_OK, VERDICT_OK_WITH_NOTES, VERDICT_BLOCKER));

    /** The shape a required field has to have. */
    public enum FieldType {

        /** A non-blank string. */
        TEXT,

        /** A JSON array — a scalar where an array is required is a contract break. */
        ARRAY,

        /**
         * A JSON boolean. A string {@code "true"} is a contract break: this field is
         * a filterable flag, the thing a later query filters blockers on, and a value
         * that is sometimes {@code true} and sometimes {@code "true"} cannot be
         * filtered at all.
         */
        BOOLEAN,

        /** A non-blank string that must also name a live actor (see {@link #HANDOFF_TARGET_FIELD}). */
        HANDLE,

        /**
         * A non-blank string that is also one of {@link #REVIEW_VERDICTS}. A value
         * outside that set is a contract break: the verdict is the field a merge
         * workflow filters on, and a verdict that is sometimes {@code "ok"} and
         * sometimes {@code "looks good to me"} cannot be filtered at all.
         */
        VERDICT,

        /**
         * A positive JSON number (WIKI4AI-230 part 5b): an id naming a registered change.
         * A number and not a string, because what it names is a numeric id — a caller who
         * writes "12" instead of 12 has to be told now, not linked to nothing later.
         */
        NUMBER,

        /**
         * A date or date-time written as ISO 8601 (WIKI4AI-246). Parsed, not
         * pattern-matched: a deadline nobody can compare against a clock is decoration.
         * A plain date is accepted too, because a question asked on Tuesday with a
         * deadline of "Friday" is a real question.
         */
        DATE_TIME
    }

    /** One required field of one kind. */
    public record Field(String name, FieldType type) {
    }

    /**
     * The contract table. One entry per kind; an empty list means "this kind requires
     * no payload at all", which is a stated rule and not an omission — {@code status}
     * and {@code note} are comments whose whole content is their body.
     */
    private static final Map<String, List<Field>> CONTRACTS = buildContracts();

    /**
     * Fields a kind accepts but does not demand. Present means typed, absent means
     * nothing — the difference from {@link #CONTRACTS}, and the reason these are not
     * simply required fields.
     */
    private static final Map<String, List<Field>> OPTIONAL = buildOptional();

    private static Map<String, List<Field>> buildContracts() {
        Map<String, List<Field>> contracts = new LinkedHashMap<>();
        contracts.put(KIND_STATUS, List.of());
        contracts.put(KIND_NOTE, List.of());
        contracts.put(KIND_RESULT, List.of(
                new Field("where", FieldType.TEXT),
                new Field("next", FieldType.TEXT),
                new Field("artifacts", FieldType.ARRAY)));
        contracts.put(KIND_BLOCKER, List.of(
                new Field("blocking", FieldType.TEXT),
                new Field("needs_human", FieldType.BOOLEAN)));
        contracts.put(KIND_HANDOFF, List.of(
                new Field(HANDOFF_TARGET_FIELD, FieldType.HANDLE),
                new Field("context", FieldType.TEXT)));
        contracts.put(KIND_DECISION, List.of(
                new Field("what", FieldType.TEXT),
                new Field("why", FieldType.TEXT),
                new Field("applies_to", FieldType.TEXT)));
        contracts.put(KIND_REVIEW, List.of(
                new Field(REVIEW_VERDICT_FIELD, FieldType.VERDICT)));
        // WIKI4AI-246. blocking, deadline and the fallback are required on purpose: the
        // acceptance criterion says an agent never waits forever, and that is only true if
        // a question cannot exist without a time and an answer to fall back on. A question
        // with no fallback is a blocker with needs_human — a different kind, with different
        // consequences.
        contracts.put(KIND_QUESTION, List.of(
                new Field(QUESTION_BLOCKING_FIELD, FieldType.BOOLEAN),
                new Field(QUESTION_DEADLINE_FIELD, FieldType.DATE_TIME),
                new Field(QUESTION_DEFAULT_FIELD, FieldType.TEXT)));
        // WIKI4AI-240: the six fields the card names. All TEXT — the audit AC only
        // works when every field a decision needs is a field of the record.
        contracts.put(KIND_APPROVAL_REQUEST, List.of(
                new Field("host", FieldType.TEXT),
                new Field("command", FieldType.TEXT),
                new Field("reason", FieldType.TEXT),
                new Field("risk", FieldType.TEXT),
                new Field("rollback", FieldType.TEXT),
                new Field("verification", FieldType.TEXT)));
        return Collections.unmodifiableMap(contracts);
    }


    private static Map<String, List<Field>> buildOptional() {
        Map<String, List<Field>> optional = new LinkedHashMap<>();
        optional.put(KIND_REVIEW, List.of(new Field(REVIEW_CHANGE_FIELD, FieldType.NUMBER)));
        // WIKI4AI-240: „príkaz alebo patch“ — command is always the instruction,
        // patch optionally carries the patch itself or a reference to it.
        // WIKI4AI-238 (D-100): 'deadline' is the same key the question contract uses —
        // one key per concept. Optional on purpose: no value means no explicit deadline
        // and the request behaves exactly as !88 shipped it (the director is named at
        // once; the owner stage falls back to the project's escalation budget). When a
        // caller does write one, it is the instant after which an undecided request is
        // also the owner's problem — it never resolves anything by itself.
        optional.put(KIND_APPROVAL_REQUEST, List.of(
                new Field("patch", FieldType.TEXT),
                new Field(QUESTION_DEADLINE_FIELD, FieldType.DATE_TIME)));
        return Collections.unmodifiableMap(optional);
    }

    /** The optional fields of a kind; empty when the kind accepts none. */
    public static List<Field> optionalFields(String kind) {
        return OPTIONAL.getOrDefault(kind, List.of());
    }
    private WorkItemCommentContract() {
    }

    /** The kinds this contract knows. A kind outside this set is not a comment kind. */
    public static Set<String> kinds() {
        return CONTRACTS.keySet();
    }

    /** Whether {@code kind} is one of the nine. */
    public static boolean isKnownKind(String kind) {
        return kind != null && CONTRACTS.containsKey(kind);
    }

    /** The required fields of a kind; empty for the kinds that require none. */
    public static List<Field> requiredFields(String kind) {
        return CONTRACTS.getOrDefault(kind, List.of());
    }

    /**
     * Check a payload against the contract of its kind.
     * <p>
     * Every violation is collected before throwing, so one response names every field
     * the caller has to fix instead of making it fix one, retry, and hit the next.
     *
     * @param kind    the kind of the comment, already normalised and already known
     * @param payload the payload as Jackson deserialised it; {@code null} when the
     *                request carried none — which for a kind with required fields is
     *                itself the violation, not a special case
     * @throws CommentContractException when the payload breaks the contract (422)
     */
    public static void validate(String kind, Map<String, Object> payload) {
        List<Field> required = requiredFields(kind);
        if (required.isEmpty()) {
            // status and note: no contract to break. A payload they do carry is
            // stored as it is.
            return;
        }

        List<String> violations = new ArrayList<>();
        for (Field field : required) {
            Object value = payload == null ? null : payload.get(field.name());
            String violation = check(field, value);
            if (violation != null) {
                violations.add(violation);
            }
        }

        for (Field field : optionalFields(kind)) {
            Object value = payload == null ? null : payload.get(field.name());
            if (value == null) {
                continue;   // absent is legal here — that is what makes it optional
            }
            String violation = check(field, value);
            if (violation != null) {
                violations.add(violation);
            }
        }

        if (KIND_QUESTION.equals(kind)) {
            String cross = checkRecommendedIsAnOption(payload);
            if (cross != null) {
                violations.add(cross);
            }
        }

        // WIKI4AI-226: a handoff may carry a structured checkpoint. Absent means the
        // handoff is exactly what it was before this story (D-85); present means the
        // structure is a contract like any other field of this table — a missing field
        // is a 422 naming it, collected together with the kind's own violations so one
        // response names everything the caller has to fix.
        if (KIND_HANDOFF.equals(kind)) {
            violations.addAll(checkpointViolations(payload));
        }

        if (!violations.isEmpty()) {
            throw new CommentContractException(kind, violations);
        }
    }

    /**
     * WIKI4AI-226: the shape of the {@code checkpoint} block of a {@code handoff}.
     *
     * <p>Kind-independent on purpose — the caller applies it to {@code handoff} only —
     * so the block's rules are readable as one unit. Field names in the messages are
     * prefixed with {@code checkpoint.} because the caller has to fix the block, not
     * the handoff around it.
     *
     * @param payload the payload as Jackson deserialised it; no key at all is legal and
     *                returns no violations — that is the state of every handoff written
     *                before this story
     * @return one message per violation, empty when the block is absent or well-formed
     */
    public static List<String> checkpointViolations(Map<String, Object> payload) {
        Object block = payload == null ? null : payload.get(CHECKPOINT_FIELD);
        if (block == null) {
            return List.of();
        }
        if (!(block instanceof Map<?, ?> checkpoint)) {
            return List.of("'" + CHECKPOINT_FIELD + "' must be an object with the fields "
                    + CHECKPOINT_REQUIRED.stream().map(Field::name).reduce(
                            (a, b) -> a + ", " + b).orElse(""));
        }
        List<String> violations = new ArrayList<>();
        for (Field field : CHECKPOINT_REQUIRED) {
            String violation = check(field, checkpoint.get(field.name()));
            if (violation != null) {
                violations.add(violation.replace("'" + field.name() + "'",
                        "'" + CHECKPOINT_FIELD + "." + field.name() + "'"));
            }
        }
        for (Field field : CHECKPOINT_OPTIONAL) {
            Object value = checkpoint.get(field.name());
            if (value == null) {
                continue;
            }
            String violation = check(field, value);
            if (violation != null) {
                violations.add(violation.replace("'" + field.name() + "'",
                        "'" + CHECKPOINT_FIELD + "." + field.name() + "'"));
            }
        }
        return violations;
    }

    /**
     * WIKI4AI-245: the shape of the three hygiene keys, for any kind.
     * <p>
     * Separate from {@link #validate} on purpose, and the caller turns these into a 400
     * rather than a 422: {@code "expires_at": "2026-13-45"} is not a breach of a kind's
     * contract — the kind is fine, the value is unreadable. Left unchecked it would only
     * surface at read time, where an unparsable timestamp in a stored row would either
     * crash an inbox read or silently mean "never expires", which is the failure mode this
     * key exists to prevent. Checking at the write door is what keeps the read door simple.
     *
     * @param payload the payload as Jackson deserialised it; {@code null} is fine and
     *                means no key at all, which is legal for all three
     * @return one message per malformed key, in the order the keys are named here;
     *         empty when every key present carries the shape its name promises
     */
    public static List<String> hygieneViolations(Map<String, Object> payload) {
        return List.copyOf(hygieneFieldViolations(payload).values());
    }

    /**
     * WIKI4AI-248: the same violations, keyed by the payload field each one is about,
     * in the same order. The key is the payload key exactly as the client wrote it
     * ({@code expires_at}, {@code supersedes}, {@code resets_queue}) — which is what
     * the {@code fieldErrors} array of the 400 body is built from, so the client is
     * told which key to change and not only that some key is wrong.
     * <p>
     * {@link #hygieneViolations(Map)} is this map's values, so the sentence the 400
     * message is joined from stays word for word what it was.
     */
    public static Map<String, String> hygieneFieldViolations(Map<String, Object> payload) {
        if (payload == null) {
            return Map.of();
        }
        Map<String, String> violations = new LinkedHashMap<>();

        Object expiresAt = payload.get(EXPIRES_AT_FIELD);
        if (expiresAt != null && !isIsoDateTime(expiresAt)) {
            violations.put(EXPIRES_AT_FIELD, "'" + EXPIRES_AT_FIELD + "' must be an ISO 8601 date or date-time"
                    + " (e.g. 2026-11-22T10:00:00Z)");
        }

        Object supersedes = payload.get(SUPERSEDES_LIST_FIELD);
        if (supersedes != null) {
            String violation = checkIdArray(SUPERSEDES_LIST_FIELD, supersedes);
            if (violation != null) {
                violations.put(SUPERSEDES_LIST_FIELD, violation);
            }
        }

        Object resetsQueue = payload.get(RESETS_QUEUE_FIELD);
        if (resetsQueue != null && !(resetsQueue instanceof Boolean)) {
            violations.put(RESETS_QUEUE_FIELD, "'" + RESETS_QUEUE_FIELD + "' must be true or false");
        }
        return violations;
    }

    /**
     * An array of positive ids — the shape {@code supersedes} promises. An element that is
     * a string, a zero or a negative number is named, because a caller that writes
     * {@code ["12"]} means an id and has to be told now rather than linked to nothing.
     */
    private static String checkIdArray(String field, Object value) {
        if (!(value instanceof List<?> list)) {
            return "'" + field + "' must be an array of comment ids";
        }
        for (Object element : list) {
            if (!(element instanceof Number number) || number.longValue() <= 0) {
                return "'" + field + "' must be an array of positive comment ids";
            }
        }
        return null;
    }

    /**
     * @return a description of the violation, or {@code null} when the field satisfies
     *         its rule
     */
    /**
     * A recommendation that names something nobody offered is worse than none: the reader
     * follows it without seeing the alternatives it was chosen over.
     */
    private static String checkRecommendedIsAnOption(Map<String, Object> payload) {
        Object recommended = payload == null ? null : payload.get(QUESTION_RECOMMENDED_FIELD);
        if (recommended == null) {
            return null;
        }
        Object options = payload.get(QUESTION_OPTIONS_FIELD);
        if (!(options instanceof List<?> list) || list.isEmpty()) {
            return "'" + QUESTION_RECOMMENDED_FIELD + "' needs '" + QUESTION_OPTIONS_FIELD
                    + "' to choose from";
        }
        if (!(recommended instanceof String text) || !list.contains(text)) {
            return "'" + QUESTION_RECOMMENDED_FIELD + "' must be one of the options";
        }
        return null;
    }

    /** Date, offset date-time or instant. Anything else is not a deadline. */
    private static boolean isIsoDateTime(Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            return false;
        }
        // Three shapes, tried in the order a human would write them. A list of method
        // references looked tidier and did not compile: the parser return types are
        // related but not interchangeable, and List.of cannot infer across them.
        try {
            java.time.LocalDate.parse(text);
            return true;
        } catch (java.time.format.DateTimeParseException ignored) {
            // not a plain date
        }
        try {
            java.time.OffsetDateTime.parse(text);
            return true;
        } catch (java.time.format.DateTimeParseException ignored) {
            // not an offset date-time
        }
        try {
            java.time.Instant.parse(text);
            return true;
        } catch (java.time.format.DateTimeParseException ignored) {
            return false;
        }
    }

    private static String check(Field field, Object value) {
        // Absent key and explicit null are the same failure: the field is not there.
        if (value == null) {
            return "'" + field.name() + "' is required";
        }
        return switch (field.type()) {
            case TEXT, HANDLE -> (value instanceof String text && !text.isBlank())
                    ? null
                    : "'" + field.name() + "' must be a non-empty text";
            case ARRAY -> value instanceof List<?>
                    ? null
                    : "'" + field.name() + "' must be an array";
            case BOOLEAN -> value instanceof Boolean
                    ? null
                    : "'" + field.name() + "' must be true or false";
            case DATE_TIME -> isIsoDateTime(value) ? null
                      : "'" + field.name() + "' must be an ISO 8601 date or date-time";

            case VERDICT -> value instanceof String text && REVIEW_VERDICTS.contains(text)
                    ? null
                    : "'" + field.name() + "' must be one of: "
                            + String.join(", ", REVIEW_VERDICTS);
            case NUMBER -> value instanceof Number n && n.longValue() > 0
                    ? null
                    : "'" + field.name() + "' must be a positive number";
        };
    }
}