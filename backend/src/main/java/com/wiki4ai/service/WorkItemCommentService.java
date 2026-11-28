package com.wiki4ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.WorkItemCommentDTO;
import com.wiki4ai.dto.WorkItemCommentRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.exception.CommentContractException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.dto.ProjectApprovalDTO;
import com.wiki4ai.dto.ProjectQuestionDTO;
import com.wiki4ai.util.Deadlines;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.repository.WorkItemCommentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.EntityNotFoundException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Comments of a work item (WIKI4AI-148) and the enforcement of their per-kind
 * contracts (WIKI4AI-149).
 *
 * <h2>The order the checks run in, and why that order</h2>
 * <ol>
 *   <li><b>Access</b> — {@code WorkItemService.requireCommentAccess}: a foreign
 *   private item is 404, a foreign public item 403. First, because nothing else
 *   about a request matters if the caller may not make it, and because answering 400
 *   for a malformed body on someone else's private item would confirm the item
 *   exists.</li>
 *   <li><b>Attribution</b> — the credential must name an actor, else 403. See
 *   {@link #create} for why a comment is the one write in this layer that refuses an
 *   unattributable caller.</li>
 *   <li><b>Required request fields</b> — {@code body} and {@code kind}: 400. These
 *   are the fields the request itself has to carry.</li>
 *   <li><b>The payload contract of the kind</b> —
 *   {@code WorkItemCommentContract.validate}: 422. The request was understood; its
 *   payload breaks a contract.</li>
 * </ol>
 *
 * <h2>400 and 422 are different failures and this class is where the line is drawn</h2>
 * <table border="1">
 *   <caption>The same endpoint, four statuses</caption>
 *   <tr><th>request</th><th>status</th><th>why</th></tr>
 *   <tr><td>{@code {"kind":"note"}} — no body</td><td><b>400</b></td>
 *       <td>{@code body} is a required field of the request; V22 declares it
 *       {@code NOT NULL}. Nothing was understood wrongly — a piece is absent.</td></tr>
 *   <tr><td>{@code {"kind":"nonsense","body":"x"}}</td><td><b>400</b></td>
 *       <td>The request names a kind the API does not have.</td></tr>
 *   <tr><td>{@code {"kind":"result","body":"x"}} — no payload</td><td><b>422</b></td>
 *       <td>Every field of the request is present and readable; the payload does not
 *       satisfy the contract of {@code result}.</td></tr>
 *   <tr><td>{@code {"kind":"blocker","body":"x","payload":{"blocking":"…","needs_human":"true"}}}
 *       </td><td><b>422</b></td>
 *       <td>{@code needs_human} was understood as a value; it is the wrong type for a
 *       filterable flag.</td></tr>
 *   <tr><td>{@code {"kind":"handoff","body":"x","payload":{"to_handle":"agent-x","context":"…"}}}
 *       where {@code agent-x} is active but has no role in this project</td><td><b>422</b></td>
 *       <td>WIKI4AI-174. The payload satisfies the shape of {@code handoff}; it names
 *       an actor who can never receive it. Same status and same reasoning as naming an
 *       actor who does not exist — a request that is fully understood and describes a
 *       silent stall.</td></tr>
 * </table>
 * A 400 tells the client its request was malformed. A 422 tells it the request was
 * fine and the payload has to change — and names which fields. Merging them would
 * make the contract unfixable by inspection, which is why WIKI4AI-149 asks for 422
 * and why {@code GlobalExceptionHandler} gained a handler for it instead of reusing
 * the 400 one.
 *
 * <h2>The filters of WIKI4AI-151: {@code kind} and {@code needs_human}</h2>
 * {@code kind} is an indexed column and is pushed into the query. {@code needs_human} is
 * a key of the {@code blocker} payload, and it is filtered by reading the item's
 * blockers and matching the decoded key — never by pattern-matching the payload TEXT,
 * which is the same refusal WIKI4AI-144 made about {@code labels}. No column was added
 * and no table was added to make it filterable. See
 * {@link #list(Long, String, String, int, int, String)} for the semantics of the two
 * filters together, and for why {@code needs_human} is a state this service stores and
 * searches, never a message this service sends.
 *
 * <h2>Comments are immutable</h2>
 * This service has a {@code create}, a {@code retract} (WIKI4AI-217 — it appends a
 * retraction comment and never touches the retracted row) and read methods, and
 * nothing else. There is no update and no delete method to call, the repository's
 * mutating methods all throw, the entity's {@code @PreUpdate} / {@code @PreRemove}
 * throw, and V22 installs a BEFORE UPDATE trigger. See {@link WorkItemComment} for
 * the four layers and why none of them is redundant.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WorkItemCommentService {

    /** Hard ceiling of one page, same shape as the timeline and documents endpoints. */
    public static final int MAX_PAGE_SIZE = 100;

    /**
     * The payload key the {@code needs_human} filter of WIKI4AI-151 reads. It is a key
     * of the {@code blocker} contract of WIKI4AI-149, not a column: V22 has no
     * {@code needs_human} column, this story adds none, and the filter decodes the JSON
     * payload instead of pattern-matching its TEXT.
     */
    public static final String NEEDS_HUMAN_FIELD = "needs_human";

    /** Default page size, same shape as the timeline and documents endpoints. */
    public static final int DEFAULT_PAGE_SIZE = 50;

    /**
     * The payload key of WIKI4AI-243: a comment carrying it declares that it replaces
     * an earlier comment of the same work item, and the read reports that fact on the
     * replaced comment as the added {@code supersededBy} field.
     * <p>
     * A payload key and not a column, and not an UPDATE of the old row: comments are
     * immutable (WIKI4AI-148 — the entity, the repository, the V22 trigger and the
     * absence of a PUT/PATCH/DELETE endpoint all refuse it), so the correction is
     * itself a new append-only comment and the flag is derived at read time by joining
     * the two. The contract of every kind is a minimum, not a closed schema
     * ({@link WorkItemCommentContract}), so this key rides along in any kind's payload;
     * the rules the key triggers (target exists on this item, author of the target is
     * the actor of this credential) are enforced here, the same way the {@code handoff}
     * rules of WIKI4AI-149/174 are enforced.
     */
    public static final String SUPERSEDES_FIELD = "supersedes_comment_id";

    /**
     * The payload key of WIKI4AI-217: a comment carrying it declares that it retracts
     * an earlier comment of the same work item. The retracted comment stays in the
     * audit and gains the added read fields {@code retracted} / {@code retractedBy} /
     * {@code retractionReason}; it is dropped from the inbox streams.
     * <p>
     * Same shape as {@link #SUPERSEDES_FIELD} from WIKI4AI-243 — a payload key, not a
     * column, and never an UPDATE of the retracted row (comments are immutable,
     * WIKI4AI-148). Unlike supersede, this key is <b>not</b> a caller-writable payload
     * key: {@code create} refuses it (422) because retraction changes what other
     * readers see, so it is written exclusively by {@link #retract}, the one door that
     * enforces author-or-admin and idempotency.
     */
    public static final String RETRACTS_FIELD = "retracts_comment_id";

    /** The reason of a retraction, stored in the retraction comment's payload. */
    public static final String RETRACTION_REASON_FIELD = "reason";

    /**
     * The payload key of WIKI4AI-229: a <b>decision</b> comment carrying it declares
     * that it replaces an earlier decision of the same work item — the decision
     * register's "nahrádza". The replaced decision is reported at read time on the
     * decisions endpoint as {@code decisionStatus: "superseded"} plus
     * {@code supersededByDecision: <successor id>}; the successor itself is
     * {@code decisionStatus: "current"}.
     * <p>
     * Same convention as {@link #SUPERSEDES_FIELD} (WIKI4AI-243) and
     * {@link #RETRACTS_FIELD} (WIKI4AI-217): a payload key, not a column, derived at
     * read time, no migration. It differs from {@link #SUPERSEDES_FIELD} in two rules,
     * both stated in {@link #requireSupersedeDecisionTarget}: only a {@code decision}
     * comment may carry it and only a {@code decision} comment may be its target (the
     * register is decisions, not any comment), and replacing a decision is allowed to
     * its author <b>or an ADMIN user</b> — a director's decision is corrected by the
     * registry's owner too, which is exactly the ADR-#577 confusion the card ends.
     */
    public static final String SUPERSEDES_DECISION_FIELD = "supersedes_decision_id";

    /**
     * The payload key of WIKI4AI-246: a <b>decision</b> comment carrying it declares
     * which {@code question} it answers. Same shape as {@link #SUPERSEDES_DECISION_FIELD}
     * from WIKI4AI-229 — a payload key, not a new request field.
     *
     * <p>Unlike that one it is <b>also</b> a column. The difference is what has to be
     * asked of the data afterwards: a superseded decision is read next to its successor,
     * while the open questions of a project are read without loading the project's
     * decisions, and "is this question answered" has to be an indexed lookup rather than
     * a scan over payload TEXT.
     */
    public static final String ANSWERS_QUESTION_FIELD = "answers_question_id";

    /**
     * WIKI4AI-263: machine-readable token of the advisory warning for a comment that
     * cites an open question of the same item by {@code #<id>} without closing it.
     * First word of the warning, for agents that branch on it — the same convention as
     * the substitution warnings of WIKI4AI-243 and the gate tokens elsewhere.
     */
    public static final String CITED_OPEN_QUESTION_TOKEN = "CITED_OPEN_QUESTION:";

    /** A plain {@code #<digits>} citation in a comment body (WIKI4AI-263 advisory). */
    private static final java.util.regex.Pattern CITED_ID_PATTERN =
            java.util.regex.Pattern.compile("#(\\d{1,18})");

    /** Upper bound on cited-open-question warnings; a body can cite many questions. */
    private static final int MAX_CITED_QUESTION_WARNINGS = 3;

    /** The decisions endpoint (WIKI4AI-229): this decision is what stands today. */
    public static final String DECISION_STATUS_CURRENT = "current";

    /** The decisions endpoint (WIKI4AI-229): a successor decision replaced this one. */
    public static final String DECISION_STATUS_SUPERSEDED = "superseded";

    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE =
            new TypeReference<>() {
            };

    private final WorkItemCommentRepository workItemCommentRepository;
    private final WorkItemRepository workItemRepository;
    private final WorkItemService workItemService;
    private final RequestActorResolver requestActorResolver;
    private final ActorRepository actorRepository;

    /**
     * WIKI4AI-217: the retract rule is "author of the target or an ADMIN user", and
     * ADMIN is a property of the {@link User} behind the credential — the same lookup
     * {@code ActorInboxService.requireInboxAccess} and the other services apply.
     */
    private final UserRepository userRepository;

    /**
     * Membership of a project, asked of the service that owns it (WIKI4AI-174). Not a
     * repository: the rule "this actor has a role in this project" is
     * {@code ProjectActorService}'s, and SPEC rule 7 says a rule is enforced where it
     * lives rather than re-derived by the caller.
     */
    private final ProjectActorService projectActorService;

    /**
     * WIKI4AI-230 part 5b: a review verdict can name a change, and the merge gate that
     * consumes it lives with the changes, not here. One direction only — the change
     * service never reads comments — so this adds no cycle.
     */
    private final WorkItemChangeService changeService;

    private final ObjectMapper objectMapper;

    /**
     * WIKI4AI-234: the secret guard runs before the save of every comment. One
     * direction only — the guard reads vault material, never comments — so no cycle.
     */
    private final SecretGuardService secretGuardService;
    /**
     * WIKI4AI-141: the two "author or ADMIN" permissions in this class (retract,
     * supersede-a-decision) are authorization decisions; the ADMIN half now runs through
     * {@link EffectiveAdmin#mayActAsAdmin} so an agent token of an ADMIN owner without
     * the {@code admin} scope cannot overwrite somebody else's comment or decision.
     */
    private final EffectiveAdmin effectiveAdmin;

    /**
     * WIKI4AI-213: who a comment names, and who therefore has to be told. Runs after the
     * save because a mention row references the comment id. Reads repositories and
     * {@code ProjectActorService} only, never back on this class, so no bean cycle.
     */
    private final WorkItemMentionService workItemMentionService;

    /**
     * WIKI4AI-238: the clock the wait-time metric reads "now" from ({@code ClockConfig},
     * the same seam {@code ResourceActionService} uses). A test replaces it with
     * {@code @MockBean Clock} and the metric becomes a deterministic difference against
     * a known horizon instead of a race with the wall clock. Only the new
     * {@code waitingMs} reads it; every existing timestamp keeps its previous source,
     * so no existing behaviour moves (D-85).
     */
    private final java.time.Clock clock;

    /**
     * WIKI4AI-238: the project's automatic approval policy, evaluated right after an
     * {@code approval_request} is stored. Runs after the save because the decision
     * names the request's id; reads the policy repository and the escalation service
     * only, never back on this class, so no bean cycle.
     */
    private final AutoApprovalPolicyService autoApprovalPolicyService;

    // ── Write: the only door in the application ───────────────────────────────

    /**
     * Append one comment to a work item.
     *
     * @param workItemId the item to comment on
     * @param dto        the request body: kind, body, payload
     * @param username   authenticated principal name
     * @return the stored comment, with its id, its author and its {@code created_at}
     * @throws EntityNotFoundException  the item does not exist, or lives in someone
     *                                  else's private project (404)
     * @throws AccessDeniedException    the item is in a public project the caller has
     *                                  no part in, or the caller's credential names no
     *                                  actor (403)
     * @throws BadRequestException      {@code body} missing or blank, or {@code kind}
     *                                  missing or not one of the nine (400)
     * @throws CommentContractException the payload breaks the contract of the kind
     *                                  (422)
     */
    @Transactional
    public WorkItemCommentDTO create(Long workItemId, WorkItemCommentRequestDTO dto, String username) {
        // 1. Access. Also the 404 of "the item does not exist". The project it answers
        //    for is the one the handoff rule of WIKI4AI-174 has to check against.
        Long projectId = workItemService.requireCommentAccess(workItemId, username);

        // 2. Attribution. A comment is a statement an actor made, so this is the one
        // write in the coordination layer that refuses a caller it cannot attribute:
        // work_items tolerate a null created_by_actor_id because an item can exist
        // before anybody is named, but a comment with no author is not a comment — it
        // is unaccountable text in a channel whose whole purpose is saying who said
        // what. A legacy JWT carries no actor and no user with a registered
        // kind='human' actor can post; the message says what to do about it.
        Long authorActorId = requestActorResolver.currentAttributionActorId(username);
        if (authorActorId == null) {
            throw new AccessDeniedException(
                    "A comment must be attributed to an actor. Authenticate with a w4a_ API token"
                            + " bound to an actor, or register a 'human' actor for this account"
                            + " under /api/v1/actors.");
        }
        return createInternal(workItemId, dto, username, authorActorId, projectId);
    }

    /**
     * The write of {@link #create}, with the author named from the outside.
     *
     * <p>WIKI4AI-216 is why this exists as a separate door. A state change is a fact the
     * board has to record even when the caller wrote no comment about it, and the caller
     * of a state change is not always somebody the comment channel can accept: a legacy
     * JWT has no actor, and the card says such a change must still be recorded — as
     * "používateľ &lt;user&gt; (bez actora)", not as an empty author. The public door
     * therefore keeps its refusal, because an unattributed comment typed by hand is
     * unaccountable text; this door takes the author as an argument, so the caller states
     * in code who the statement belongs to, and null here is a decision rather than an
     * omission.
     *
     * <p>Everything else is the same write: the same contract validation, the same
     * hygiene-key and target checks, the same secret guard of WIKI4AI-234. An automatic
     * comment is not exempt from any of them — a caller-supplied reason travels through
     * this path into a comment, and a reason carrying a vault value must be refused just
     * like a comment carrying one.
     */
    WorkItemCommentDTO createInternal(Long workItemId, WorkItemCommentRequestDTO dto, String username,
                                      Long authorActorId, Long projectId) {
        // 3. Required request fields -> 400.
        String body = requireBody(dto);
        String kind = normalizeKind(dto.getKind());

        // 4. The payload contract of the kind -> 422. One place knows the rules.
        WorkItemCommentContract.validate(kind, dto.getPayload());
        // 4b. WIKI4AI-245: the inbox-hygiene keys belong to no kind, and a malformed one
        //     is a malformed request field rather than a broken contract — so 400 naming
        //     the key, the same class of answer as a missing body or an unknown kind.
        //     Checked here because the alternative is an unparsable 'expires_at' sitting
        //     in a stored row, where it can only surface as a read-time failure.
        requireHygieneKeys(dto.getPayload());
        if (WorkItemCommentContract.KIND_HANDOFF.equals(kind)) {
            requireHandoffTarget(dto.getPayload(), projectId);
        }
        // 5. WIKI4AI-243: a comment may name an earlier comment of this item that it
        //    replaces. Same reasoning as the handoff rules above: the request was
        //    understood, so naming a comment that does not exist, lives on another
        //    item, or belongs to another author is a payload problem (422) or an
        //    authorization problem (403) — never a 400.
        requireSupersedeTarget(dto.getPayload(), kind, workItemId, authorActorId);
        // WIKI4AI-245: the array form of the same relation. Its shape was 400 material
        // (requireHygieneKeys, above); a target that does not exist or belongs to another
        // item is 422 material, and it is the very same rule the key above enforces — so it
        // runs through the same method rather than a copy of it.
        requireSupersedesListTargets(dto.getPayload(), kind, workItemId);
        // WIKI4AI-229: the decision register's "nahrádza". Same placement reasoning as
        // the supersede key above: the request was understood, so a bad target is a
        // payload problem (422) and a permission problem is one (403) — never a 400.
        requireSupersedeDecisionTarget(dto.getPayload(), kind, workItemId, authorActorId, username);
        // WIKI4AI-230 part 5b: a review may name the change its verdict judges. Same
        // placement reasoning as the two keys above: the request was understood, so a
        // change id that names nothing, or belongs to another item, is a payload problem
        // (422) — never a 400. The gate is read BEFORE the comment is stored, because the
        // event that follows is about a flip, and a flip needs both sides of it.
        Long reviewChangeId = requireReviewChangeTarget(dto.getPayload(), kind, workItemId);
        MergeGate gateBeforeReview = reviewChangeId == null ? null
                : changeService.gateOf(workItemId, reviewVerdicts(workItemId), reviewChangeId);
        // WIKI4AI-217: 'retracts_comment_id' is not a caller-writable key. A
        // retraction hides its target from the inbox streams, so it is written only
        // by retract(), which checks author-or-admin and keeps the audit idempotent.
        // A hand-written key would let any commenter silence any other comment.
        refuseHandwrittenRetractionKey(dto.getPayload(), kind);
        // WIKI4AI-240: same reasoning as the retraction key above. The approval keys
        // change who may act on a host, so they are written exclusively by
        // decideApproval(), the door that enforces human-decider and no-self-approval.
        refuseHandwrittenApprovalKeys(dto.getPayload(), kind);

        // WIKI4AI-234: the secret guard runs BEFORE the save — the card's acceptance is
        // that a comment carrying a vault value is never stored. It is placed after the
        // contract checks so that an existing 422 for a broken contract keeps its exact
        // shape, and it scans the body AND every string of the payload (a handoff hides
        // its text in payload.context, a decision in payload.what/why). A vault-value
        // match is refused unconditionally; a known-format finding can be marked as a
        // false alarm by repeating the request with allowSecretFindings=true.
        List<SecretGuardService.Segment> segments = new ArrayList<>();
        segments.add(new SecretGuardService.Segment("komentár", body));
        for (String payloadText : SecretGuardService.payloadStrings(dto.getPayload())) {
            segments.add(new SecretGuardService.Segment("payload", payloadText));
        }
        secretGuardService.guard("komentár", segments, username,
                Boolean.TRUE.equals(dto.getAllowSecretFindings()));

        WorkItemComment saved = workItemCommentRepository.save(WorkItemComment.builder()
                .workItemId(workItemId)
                .authorActorId(authorActorId)
                .kind(kind)
                .body(body)
                .payload(toJson(dto.getPayload()))
                .answersQuestionId(resolveAnsweredQuestion(workItemId, kind, dto.getPayload()))
                .build());

        log.debug("work_item_comments: kind={} item={} author={}", kind, workItemId, authorActorId);
        WorkItemCommentDTO created = convertToDTO(saved);

        // WIKI4AI-230 part 5b: the verdict is stored, so the plan can be recomputed with
        // it. The event fires only when this verdict is what made the change mergeable:
        // a ready_to_merge that repeats on every re-review is an inbox that fills itself,
        // and an agent woken twice for one fact wakes twice for nothing.
        if (reviewChangeId != null) {
            MergeGate gateAfterReview = changeService.gateOf(workItemId, reviewVerdicts(workItemId), reviewChangeId);
            if (gateAfterReview == MergeGate.READY && gateBeforeReview != MergeGate.READY) {
                changeService.recordReadyToMerge(workItemId, reviewChangeId, authorActorId);
            }
        }

        // WIKI4AI-213: the comment is stored, so its mentions can be recorded now — a
        // mention row references the comment id. This is the delivery half of the card: an
        // @handle in the text becomes a row that the inbox hands to the named actor even
        // when the item is not theirs. Unknown handles and actors that are not members of
        // this project come back as warnings, never as a refusal, and never as silence:
        // the incident this card reports was an author believing a handoff had happened.
        WorkItemMentionService.MentionOutcome mentions =
                workItemMentionService.recordMentions(saved, projectId);

        // WIKI4AI-238: the request is stored, so a project policy can decide it now —
        // the decision names the request's id, exactly like the mention row above names
        // the comment. The agent's 201 response then already carries the derived
        // approvalStatus, so "asked and answered in one call" is visible without a
        // second read; a policy that does not match (or cannot execute) leaves the
        // request pending for a human, byte-for-byte the pre-V49 behaviour.
        if (WorkItemComment.KIND_APPROVAL_REQUEST.equals(kind)) {
            autoApprovalPolicyService.tryAutoResolve(saved, projectId).ifPresent(res ->
                    applyApprovalDecision(created, new ApprovalDecision(
                            res.decisionCommentId(), res.outcome(), res.reason(),
                            res.deciderActorId(), res.decidedAt(), true)));
        }

        // WIKI4AI-243: advisory warnings, never a refusal. The comment above is stored
        // exactly as it arrived; the warnings only tell the author what the text looks
        // like. A body with no trace leaves the field null, and the DTO omits null
        // fields, so the 201 response of every existing caller is byte-for-byte what
        // it was before this story.
        List<String> warnings = new ArrayList<>(CommentSubstitutionWarnings.detect(saved.getBody()));
        warnings.addAll(mentions.warnings());

        // WIKI4AI-263: two more advisory checks, same mechanism, same rule — the comment
        // is stored exactly as sent and the response only says what the text looks like.
        // (a) A question whose default_if_no_answer performs a privileged action (merge,
        //     deploy, host change) — the incident: question 1290's default was a fast-lane
        //     merge on a project whose rule required review, and the default executed the
        //     bypass when nobody answered. The DTO carries the machine-readable twin.
        // (b) A comment citing '#<id>' of a question that is still open on this item —
        //     the incident: a comment discussed the question, nobody closed it, and the
        //     project's open-question list kept showing a question already decided.
        if (WorkItemCommentContract.KIND_QUESTION.equals(kind)) {
            String policyWarning = QuestionDefaultPolicyWarnings.detect(dto.getPayload());
            if (policyWarning != null) {
                warnings.add(policyWarning);
                created.setDefaultRequiresPolicy(true);
            }
        }
        warnings.addAll(citedOpenQuestionWarnings(saved, kind));

        if (!warnings.isEmpty()) {
            created.setWarnings(warnings);
        }
        return created;
    }

    /**
     * WIKI4AI-263 (b): advisory warnings for a comment that cites an <b>open question of
     * the same work item</b> by its plain {@code #<id>} form without answering it.
     *
     * <p>The incident: an agent wrote a comment discussing question 1290 and referenced it
     * as "#1290"; the discussion settled the matter, but nothing closed the question — the
     * closure is a {@code decision} comment carrying {@code answers_question_id}
     * (WIKI4AI-246) — so the question sat in the project's open list for hours and another
     * agent re-litigated it. A citation is not a closure and this method does not pretend
     * otherwise; it only makes the gap visible in the same response, naming the exact fix.
     *
     * <p>Deliberately narrow, because an advisory that fires on everything is an advisory
     * nobody reads:
     * <ul>
     *   <li>only ids that <b>exist, live on this same work item, and are kind=question</b>
     *   produce a warning — a citation of a note, of a comment on another item, or of a
     *   nonexistent id stays silent (inventing a warning for "#42" when #42 is nothing
     *   would train agents to ignore the field);</li>
     *   <li>an already-answered question stays silent — the gap this warns about is the
     *   open one;</li>
     *   <li>a {@code decision} carrying {@code answers_question_id} for that id stays
     *   silent — it <i>is</i> the closure;</li>
     *   <li>the comment's own id is skipped (a body quoting itself is not a citation).</li>
     * </ul>
     */
    private List<String> citedOpenQuestionWarnings(WorkItemComment saved, String kind) {
        String body = saved.getBody();
        if (body == null || body.indexOf('#') < 0) {
            return List.of();
        }
        Long answeredByThis = WorkItemCommentContract.KIND_DECISION.equals(kind)
                ? saved.getAnswersQuestionId() : null;
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = CITED_ID_PATTERN.matcher(body);
        java.util.Set<Long> warned = new java.util.HashSet<>();
        while (m.find() && out.size() < MAX_CITED_QUESTION_WARNINGS) {
            long citedId;
            try {
                citedId = Long.parseLong(m.group(1));
            } catch (NumberFormatException ignored) {
                continue; // an id too long for a long is not one of ours
            }
            if (citedId <= 0 || citedId == saved.getId() || !warned.add(citedId)) {
                continue;
            }
            WorkItemComment cited = workItemCommentRepository.findById(citedId).orElse(null);
            if (cited == null || !saved.getWorkItemId().equals(cited.getWorkItemId())
                    || !WorkItemCommentContract.KIND_QUESTION.equals(cited.getKind())) {
                continue;
            }
            if (citedId == (answeredByThis == null ? -1L : answeredByThis)) {
                continue; // this very comment is the answer
            }
            boolean alreadyAnswered = !workItemCommentRepository
                    .findByKindAndAnswersQuestionIdIn(WorkItemCommentContract.KIND_DECISION,
                            List.of(citedId)).isEmpty();
            if (alreadyAnswered) {
                continue;
            }
            out.add(CITED_OPEN_QUESTION_TOKEN + " this comment cites #" + citedId
                    + ", an open question of this work item, without closing it. If the"
                    + " discussion settled it, close it: post a decision comment whose payload"
                    + " carries answers_question_id=" + citedId + " (workitem_decision"
                    + " answers_question_id=..., or the CLI --answers-question flag) — until"
                    + " then it stays in the project's open-question list (WIKI4AI-246)."
                    + " The comment was stored exactly as sent; this is advisory.");
        }
        return out;
    }

    // ── Write: retract (WIKI4AI-217) — the second door, and it only appends ────

    /**
     * Retract one comment: append a retraction comment and mark the target as
     * withdrawn (WIKI4AI-217).
     *
     * <h2>What a retraction is, and what it is not</h2>
     * The target row is <b>not touched</b> — it is immutable (WIKI4AI-148, four
     * enforcement layers) and the audit keeps every statement ever made. What changes
     * is what readers derive: the target gains the read fields {@code retracted},
     * {@code retractedBy} and {@code retractionReason}, and the inbox streams drop it
     * so agents stop re-reading a comment its author withdrew. The retraction itself
     * is an ordinary append-only {@code note} comment carrying the payload key
     * {@link #RETRACTS_FIELD} — the same convention WIKI4AI-243 established for
     * {@link #SUPERSEDES_FIELD}, with no migration and no new column.
     *
     * <h2>The checks, in order</h2>
     * <ol>
     *   <li><b>Access to the item</b> — the same door as {@code create} and
     *   {@code list}: foreign private item 404, foreign public item 403.</li>
     *   <li><b>Attribution</b> — the credential must name an actor, else 403.</li>
     *   <li><b>Required request field</b> — {@code reason} non-blank, else 400. A
     *   retraction without a reason is exactly the confusion this card exists to
     *   end: readers must learn WHY a statement was withdrawn.</li>
     *   <li><b>The target</b> — a comment with that id must exist <b>on this work
     *   item</b>, else 404. Unlike the supersede key of WIKI4AI-243 (a payload key,
     *   where a bad target is a payload mistake and 422), the id here is a path
     *   segment naming a resource: naming something that is not there is 404.</li>
     *   <li><b>Permission</b> — the author of the target, or an ADMIN user; anyone
     *   else 403. A target whose author left the registry (null) is retractable by
     *   ADMIN only.</li>
     *   <li><b>Idempotency</b> — an already-retracted comment returns its current
     *   retracted view with <b>no second audit row</b>. Re-POSTing a retraction is a
     *   retry, not a new statement; duplicating the audit would make the newest
     *   retraction ambiguous and punish the honest client that retried after a
     *   dropped response.</li>
     * </ol>
     *
     * @param workItemId the item whose comment is retracted (path)
     * @param commentId  the comment to retract (path)
     * @param reason     why it is withdrawn; required, non-blank
     * @param username   authenticated principal name
     * @return the target comment's DTO annotated with {@code retracted: true},
     *         {@code retractedBy} and {@code retractionReason}
     * @throws EntityNotFoundException the comment does not exist, or not on this
     *                                 item (404)
     * @throws AccessDeniedException   credential names no actor, or the caller is
     *                                 neither the target's author nor ADMIN (403)
     * @throws BadRequestException     {@code reason} missing or blank (400)
     */
    @Transactional
    public WorkItemCommentDTO retract(Long workItemId, Long commentId, String reason, String username) {
        // 1. Access — identical semantics to create/list, including the 404 of a
        //    foreign private item.
        workItemService.requireCommentAccess(workItemId, username);

        // 2. Attribution.
        Long callerActorId = requestActorResolver.currentAttributionActorId(username);
        if (callerActorId == null) {
            throw new AccessDeniedException(
                    "A retraction must be attributed to an actor. Authenticate with a w4a_ API token"
                            + " bound to an actor, or register a 'human' actor for this account"
                            + " under /api/v1/actors.");
        }

        // 3. Required request field -> 400.
        if (reason == null || reason.isBlank()) {
            throw new BadRequestException(
                    "A retraction requires a non-blank 'reason': readers must see why the comment"
                            + " was withdrawn. Body: {\"reason\": \"...\"}", "reason");
        }

        // 4. The target -> 404. The workItemId check is not decoration: it keeps the
        //    path honest (comment X of item A cannot be retracted through item B) and
        //    it is what makes the derived flag unambiguous — a retraction comment
        //    lives on the same item as its target, exactly like the supersede
        //    relation of WIKI4AI-243.
        WorkItemComment target = workItemCommentRepository.findById(commentId).orElse(null);
        if (target == null || !workItemId.equals(target.getWorkItemId())) {
            throw new EntityNotFoundException(
                    "Comment " + commentId + " does not exist on work item " + workItemId);
        }

        // 5. Permission: author or ADMIN -> else 403.
        User user = resolveUser(username);
        boolean admin = effectiveAdmin.mayActAsAdmin(user);
        if (!admin && (target.getAuthorActorId() == null
                || !target.getAuthorActorId().equals(callerActorId))) {
            throw new AccessDeniedException(
                    "Only the author of comment " + commentId
                            + (target.getAuthorActorId() == null ? " (whose author left the registry)"
                                                                 : " (actor " + target.getAuthorActorId() + ")")
                            + " or an ADMIN user may retract it; this credential names actor "
                            + callerActorId + ".");
        }

        // 6. Idempotency: already retracted -> the current view, no second audit row.
        Map<Long, Retraction> existing = retractionMap(workItemId);
        Retraction already = existing.get(commentId);
        if (already != null) {
            WorkItemCommentDTO view = convertToDTO(target);
            applyRetraction(view, already);
            return view;
        }

        // 7. Append the retraction comment. The target row is never written to; the
        //    retraction is itself a comment, and the flag is derived at read time.
        String trimmedReason = reason.trim();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(RETRACTS_FIELD, commentId);
        payload.put(RETRACTION_REASON_FIELD, trimmedReason);
        WorkItemComment saved = workItemCommentRepository.save(WorkItemComment.builder()
                .workItemId(workItemId)
                .authorActorId(callerActorId)
                .kind(WorkItemComment.KIND_NOTE)
                .body("Retracted comment #" + commentId + ": " + trimmedReason)
                .payload(toJson(payload))
                .build());

        log.debug("work_item_comments: retraction kind=note item={} target={} author={}",
                workItemId, commentId, callerActorId);
        WorkItemCommentDTO view = convertToDTO(target);
        applyRetraction(view, new Retraction(saved.getId(), trimmedReason));
        return view;
    }

    // ── Write: Approve/Deny (WIKI4AI-240) — the third door, and it only appends ──

    /**
     * Decide an {@code approval_request}: append a {@code decision} comment keyed to
     * the request and return the request's view with its derived status (WIKI4AI-240).
     *
     * <h2>What a decision is, and what it is not</h2>
     * The request row is <b>not touched</b> — comments are immutable (WIKI4AI-148) and
     * the audit keeps the request exactly as the agent wrote it. The decision is an
     * ordinary append-only {@code decision} comment carrying the payload keys
     * {@code approval_request_comment_id} and {@code approval_outcome} — the same
     * convention as {@link #SUPERSEDES_FIELD} (243), {@link #RETRACTS_FIELD} (217) and
     * {@link #SUPERSEDES_DECISION_FIELD} (229): a payload key, not a column, derived at
     * read time, <b>no migration</b>. Because it is a {@code decision} comment it is
     * visible in the decision register of WIKI4AI-229, and because it is a comment on
     * the item the requesting agent holds, it reaches that agent's inbox through the
     * existing {@code comment} stream — the inbox itself does not change (D-85).
     *
     * <h2>Who may decide</h2>
     * The card names the decider: a human / the director. So the deciding actor must be
     * a {@code kind='human'} actor — an agent credential is refused (403), which is
     * what makes the hand-written payload keys above worth refusing: an agent must not
     * approve its own request, and it must not approve anybody's. On top of that the
     * decider must not be the author of the request even if both are human: approving
     * one's own host change is the exact failure the card exists to end.
     *
     * <h2>The checks, in order</h2>
     * <ol>
     *   <li><b>Access to the item</b> — the same door as {@code create}/{@code list}
     *   (foreign private 404, foreign public 403).</li>
     *   <li><b>Attribution</b> — the credential must name an actor, else 403.</li>
     *   <li><b>Required request fields</b> — {@code decision} is {@code approve} or
     *   {@code deny}, {@code reason} non-blank; anything else 400, the retract
     *   convention. A decision without a reason is an audit that says only that
     *   somebody pressed a button.</li>
     *   <li><b>The target</b> — a comment with that id must exist <b>on this work
     *   item</b> and be an {@code approval_request}, else 404: the id is a path
     *   segment naming a resource, and naming something that is not there (or is not a
     *   request) is 404, the retract precedent.</li>
     *   <li><b>Permission</b> — human actor, and not the request's author; else 403.</li>
     *   <li><b>Idempotency</b> — an already-decided request returns its current view
     *   with <b>no second audit row</b>. Re-POSTing a decision is a retry, not a new
     *   statement; two decisions for one request would make "what was approved"
     *   ambiguous. Changing a decision that stands is not a retry: supersede it
     *   through the register (WIKI4AI-229).</li>
     * </ol>
     *
     * @param workItemId the item carrying the request (path)
     * @param requestId  the {@code approval_request} comment being decided (path)
     * @param decision   {@code "approve"} or {@code "deny"}
     * @param reason     why; required, non-blank — stored as the decision's {@code why}
     * @param username   authenticated principal name
     * @return the request's DTO annotated with {@code approvalStatus},
     *         {@code decisionCommentId} and {@code decisionReason}
     */
    @Transactional
    public WorkItemCommentDTO decideApproval(Long workItemId, Long requestId, String decision,
                                             String reason, String username) {
        // 1. Access — identical semantics to create/list/retract.
        workItemService.requireCommentAccess(workItemId, username);

        // 2. Attribution.
        Long deciderActorId = requestActorResolver.currentAttributionActorId(username);
        if (deciderActorId == null) {
            throw new AccessDeniedException(
                    "An approval decision must be attributed to an actor. Authenticate with a w4a_"
                            + " API token bound to an actor, or register a 'human' actor for this"
                            + " account under /api/v1/actors.");
        }

        // 3. Required request fields -> 400.
        String outcome = normalizeApprovalDecision(decision);
        if (reason == null || reason.isBlank()) {
            throw new BadRequestException(
                    "An approval decision requires a non-blank 'reason': the audit of who approved"
                            + " a host change must also say why. Body: {\"decision\": \"approve\","
                            + " \"reason\": \"...\"}", "reason");
        }

        // 4. The target -> 404. Path segment, so a missing or wrong-kind target is 404,
        //    exactly like retract's target.
        WorkItemComment request = workItemCommentRepository.findById(requestId).orElse(null);
        if (request == null || !workItemId.equals(request.getWorkItemId())
                || !WorkItemComment.KIND_APPROVAL_REQUEST.equals(request.getKind())) {
            throw new EntityNotFoundException(
                    "Approval request " + requestId + " does not exist on work item " + workItemId
                            + " (the target must be a comment of kind 'approval_request').");
        }

        // 5. Permission: a human actor, and not the author of the request -> else 403.
        Actor decider = actorRepository.findById(deciderActorId).orElse(null);
        if (decider == null || !Actor.KIND_HUMAN.equals(decider.getKind())) {
            throw new AccessDeniedException(
                    "Only a human actor may decide an approval request (WIKI4AI-240): this credential"
                            + " names " + (decider == null ? "no registered actor"
                                                            : "actor '" + decider.getHandle()
                                                              + "' of kind '" + decider.getKind() + "'")
                            + ". A host change is approved by a person, not by the agent asking for it.");
        }
        if (deciderActorId.equals(request.getAuthorActorId())) {
            throw new AccessDeniedException(
                    "Actor '" + decider.getHandle() + "' authored approval request " + requestId
                            + " and cannot decide it; the Approve/Deny decision belongs to somebody"
                            + " else (WIKI4AI-240).");
        }

        // 6. Idempotency: already decided -> the current view, no second audit row.
        Map<Long, ApprovalDecision> existing = approvalDecisionMap(workItemId);
        ApprovalDecision already = existing.get(requestId);
        if (already != null) {
            WorkItemCommentDTO view = convertToDTO(request);
            applyApprovalDecision(view, already);
            return view;
        }

        // 7. Append the decision comment. The request row is never written to; the
        //    relation lives in this comment's payload and is derived at read time.
        String trimmedReason = reason.trim();
        String host = hostOf(request);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("what", "approval_request #" + requestId + " on host '" + host + "': " + outcome);
        payload.put("why", trimmedReason);
        payload.put("applies_to", "work item " + workItemId + ", approval request comment " + requestId);
        payload.put(WorkItemCommentContract.APPROVAL_REQUEST_FIELD, requestId);
        payload.put(WorkItemCommentContract.APPROVAL_OUTCOME_FIELD, outcome);
        WorkItemComment saved = workItemCommentRepository.save(WorkItemComment.builder()
                .workItemId(workItemId)
                .authorActorId(deciderActorId)
                .kind(WorkItemComment.KIND_DECISION)
                .body("Approval request #" + requestId + " on host '" + host + "' " + outcome + ": "
                        + trimmedReason)
                .payload(toJson(payload))
                .build());

        log.debug("work_item_comments: approval decision={} item={} request={} outcome={} decider={}",
                saved.getId(), workItemId, requestId, outcome, deciderActorId);
        WorkItemCommentDTO view = convertToDTO(request);
        applyApprovalDecision(view, new ApprovalDecision(saved.getId(), outcome, trimmedReason,
                deciderActorId, saved.getCreatedAt(), false));
        return view;
    }

    /**
     * Normalize the Approve/Deny value. The UI sends {@code approve}/{@code deny};
     * an unknown value is 400 naming the allowed ones — the request is malformed,
     * nothing about a payload contract has been evaluated.
     *
     * @return the stored outcome: {@code approved} or {@code denied}
     */
    private String normalizeApprovalDecision(String decision) {
        if (decision == null || decision.isBlank()) {
            throw new BadRequestException("Field 'decision' is required. Allowed values: approve, deny.",
                    "decision");
        }
        String value = decision.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "approve", "approved" -> WorkItemCommentContract.APPROVAL_OUTCOME_APPROVED;
            case "deny", "denied" -> WorkItemCommentContract.APPROVAL_OUTCOME_DENIED;
            default -> throw new BadRequestException("Invalid value for field 'decision': '" + decision
                    + "'. Allowed values: approve, deny.", "decision");
        };
    }

    /**
     * What a decision records about one approval request: the decision comment, its
     * outcome, its reason, the actor that decided, when it was written (the end of the
     * wait for the WIKI4AI-238 metric), and whether the project's automatic policy
     * wrote it rather than a human (WIKI4AI-238). Highest decision comment id wins —
     * the "newest statement" rule the other maps apply. (Idempotency means a second
     * decision through this door never gets written; the rule only matters for rows
     * that predate the door or were written outside it.)
     */
    private record ApprovalDecision(Long decisionCommentId, String outcome, String reason,
                                    Long deciderActorId, java.time.LocalDateTime decidedAt,
                                    boolean autoResolved) {
    }

    /**
     * The approval keys are written exclusively by {@link #decideApproval}. A caller
     * putting them into a {@code create} payload is understood — and refused (422, the
     * retract precedent): an agent smuggling {@code approval_request_comment_id} into
     * its own decision comment would approve its own host change through the door that
     * checks nothing.
     */
    private void refuseHandwrittenApprovalKeys(Map<String, Object> payload, String kind) {
        if (payload == null) {
            return;
        }
        if (payload.containsKey(WorkItemCommentContract.APPROVAL_REQUEST_FIELD)
                || payload.containsKey(WorkItemCommentContract.APPROVAL_OUTCOME_FIELD)) {
            throw new CommentContractException(kind, List.of(
                    "'" + WorkItemCommentContract.APPROVAL_REQUEST_FIELD + "' and '"
                            + WorkItemCommentContract.APPROVAL_OUTCOME_FIELD + "' are not payload keys"
                            + " a caller may write. An Approve/Deny decision is recorded by"
                            + " POST /api/v1/work-items/{workItemId}/approvals/{requestId}/decision"
                            + " with {\"decision\": \"approve|deny\", \"reason\": \"...\"}; that"
                            + " endpoint enforces a human decider and appends the decision itself."));
        }
    }

    /**
     * The approval relation of one work item: request comment id → its decision. One
     * read of the item's comments (the derived query the other maps ride), whole-key
     * matching on the decoded payload JSON — the payload TEXT is never pattern-matched
     * and the WIKI4AI-151/152 guards forbid even a derived query named after it.
     */
    private Map<Long, ApprovalDecision> approvalDecisionMap(Long workItemId) {
        Map<Long, ApprovalDecision> map = new HashMap<>();
        collectApprovalDecisions(workItemCommentRepository
                .findByWorkItemIdOrderByCreatedAtAscIdAsc(workItemId), map);
        return map;
    }

    /**
     * The same relation over a set of work items (WIKI4AI-238): one read instead of one
     * per item, which is what lets the project-level approvals list stay two queries no
     * matter how large the project is. One rule, one collector — the per-item map and the
     * per-project list cannot derive "decided" differently, because they run the same code.
     */
    private Map<Long, ApprovalDecision> approvalDecisionMapForItems(Collection<Long> workItemIds) {
        Map<Long, ApprovalDecision> map = new HashMap<>();
        collectApprovalDecisions(workItemCommentRepository
                .findByWorkItemIdInAndKindOrderByCreatedAtAscIdAsc(
                        workItemIds, WorkItemComment.KIND_DECISION), map);
        return map;
    }

    /** The one payload rule: a decision names a request only with a positive id and an enumerated outcome. */
    private void collectApprovalDecisions(Iterable<WorkItemComment> comments,
                                          Map<Long, ApprovalDecision> map) {
        for (WorkItemComment comment : comments) {
            if (!WorkItemComment.KIND_DECISION.equals(comment.getKind())
                    || comment.getPayload() == null) {
                continue;
            }
            Map<String, Object> payload = toMap(comment.getPayload());
            if (payload == null) {
                continue;
            }
            Object raw = payload.get(WorkItemCommentContract.APPROVAL_REQUEST_FIELD);
            Object outcome = payload.get(WorkItemCommentContract.APPROVAL_OUTCOME_FIELD);
            if (raw instanceof Number n && n.longValue() > 0
                    && (WorkItemCommentContract.APPROVAL_OUTCOME_APPROVED.equals(outcome)
                        || WorkItemCommentContract.APPROVAL_OUTCOME_DENIED.equals(outcome))) {
                // The reason of a decision is its 'why' — the decision contract's field,
                // not the retraction's 'reason'.
                Object why = payload.get("why");
                map.merge(n.longValue(),
                        new ApprovalDecision(comment.getId(), String.valueOf(outcome),
                                why instanceof String text && !text.isBlank() ? text : null,
                                comment.getAuthorActorId(), comment.getCreatedAt(),
                                Boolean.TRUE.equals(payload.get(
                                        AutoApprovalPolicyService.AUTO_RESOLVED_FIELD))),
                        (older, newer) -> older.decisionCommentId() >= newer.decisionCommentId()
                                ? older : newer);
            }
        }
    }

    /** The host an approval request names; a fallback so an odd row never breaks a read. */
    private String hostOf(WorkItemComment request) {
        Map<String, Object> payload = toMap(request.getPayload());
        Object host = payload == null ? null : payload.get("host");
        return host instanceof String text && !text.isBlank() ? text : "(unknown host)";
    }

    /**
     * Fill the added approval fields of the given DTOs (WIKI4AI-240). Only
     * {@code approval_request} comments are annotated; every other DTO keeps the
     * fields null and the {@code NON_NULL} inclusion keeps them out of the JSON, so
     * the read response of every existing comment is byte-for-byte what it was (D-85).
     */
    private void annotateApprovalStatus(Long workItemId, List<WorkItemCommentDTO> dtos) {
        List<WorkItemCommentDTO> requests = dtos.stream()
                .filter(dto -> WorkItemComment.KIND_APPROVAL_REQUEST.equals(dto.getKind()))
                .collect(Collectors.toList());
        if (requests.isEmpty()) {
            return;
        }
        Map<Long, ApprovalDecision> decisions = approvalDecisionMap(workItemId);
        for (WorkItemCommentDTO dto : requests) {
            ApprovalDecision decision = decisions.get(dto.getId());
            if (decision == null) {
                dto.setApprovalStatus("pending");
            } else {
                applyApprovalDecision(dto, decision);
            }
        }
    }

    /** The added fields of one decided request DTO. Never touches the request row. */
    private void applyApprovalDecision(WorkItemCommentDTO dto, ApprovalDecision decision) {
        dto.setApprovalStatus(decision.outcome());
        dto.setDecisionCommentId(decision.decisionCommentId());
        dto.setDecisionReason(decision.reason());
        // WIKI4AI-238: only a decided request reaches this method, so the marker is
        // always meaningful here — true for a policy-made decision, false for a human
        // one. A pending request never gets the field at all (NON_NULL, D-85).
        dto.setApprovalAutoResolved(decision.autoResolved());
    }

    // ── Reads ─────────────────────────────────────────────────────────────────

    /**
     * The comments of one work item, oldest first, paginated (AC of WIKI4AI-148).
     * <p>
     * Access is checked here rather than in the controller: this method takes the
     * caller's username anyway, and a read method that can be called by a bean that
     * forgot to check is a read method that leaks.
     *
     * @param workItemId the item whose comments are read
     * @param kind       optional kind filter, or null for every kind
     * @param page       0-indexed page number
     * @param size       page size, clamped to 1..{@value #MAX_PAGE_SIZE}
     * @param username   authenticated principal name
     */
    public Page<WorkItemCommentDTO> list(Long workItemId, String kind, int page, int size, String username) {
        return list(workItemId, kind, null, page, size, username);
    }

    /**
     * The comments of one work item with the filters of WIKI4AI-151.
     *
     * <h2>{@code kind} is a column filter; {@code needs_human} is a payload filter</h2>
     * {@code kind} is an indexed column of V22 ({@code idx_wic_item_kind}), so it is
     * pushed into the query. {@code needs_human} is not a column and this story adds
     * neither a column nor a table: it is a key inside the JSON {@code payload} TEXT of
     * a {@code blocker} comment, guaranteed to be there and to be a JSON boolean by the
     * contract of WIKI4AI-149. Filtering it in SQL would mean pattern-matching a TEXT
     * column, which is what WIKI4AI-144 already refused for {@code labels} for the same
     * reason: a substring test on a TEXT column matches things the filter never asked
     * for. So the item's {@code blocker} comments are read — one indexed query, bounded
     * by how many blockers one item has — decoded into their payload map, and matched on
     * the whole key. Same method as the label filter, applied to JSON instead of a
     * comma-separated list.
     *
     * <h2>{@code needs_human} is a property of {@code blocker} and of nothing else</h2>
     * The other five kinds have no such field in their contract, so the filter narrows
     * the read to {@code blocker} comments. Combined with a {@code kind} that is not
     * {@code blocker} the two filters cannot both be satisfied, and the answer is a
     * defined one rather than an error: an <b>empty page</b> (200, {@code totalElements
     * = 0}). "Give me the decisions that need a human" is a coherent question with an
     * empty answer; making it a 400 would turn a valid combination into a malformed
     * request.
     *
     * <p>
     * A comment whose payload carries no {@code needs_human} key, or carries it as
     * something that is not a JSON boolean, matches <b>neither</b> {@code true} nor
     * {@code false}. Absence is not false: reporting it as false would invent a fact
     * about a comment that never stated one.
     *
     * <p>
     * <b>This filter is a read.</b> {@code needs_human=true} is a state an agent records
     * about a blocker, and the only thing this API does with it is store it and let
     * somebody find it. There is no notification, no e-mail, no scheduler and no
     * {@code @Scheduled} task behind it — wiki4ai never pokes a human; a human (or the
     * agent watching the board) queries for it.
     *
     * @param workItemId the item whose comments are read
     * @param kind       optional kind filter, or null for every kind
     * @param needsHuman optional {@code needs_human} filter: {@code "true"} or
     *                   {@code "false"}; null or blank means no filter. Any other value
     *                   is 400.
     * @param page       0-indexed page number
     * @param size       page size, clamped to 1..{@value #MAX_PAGE_SIZE}
     * @param username   authenticated principal name
     */
    public Page<WorkItemCommentDTO> list(Long workItemId, String kind, String needsHuman,
                                         int page, int size, String username) {
        workItemService.requireCommentAccess(workItemId, username);

        int pageSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        int pageNumber = Math.max(page, 0);
        // No Sort in the Pageable on purpose: the repository method already carries
        // the ordering (createdAt ASC, id ASC) and putting it in both places would
        // only make the generated ORDER BY harder to read.
        Pageable pageable = PageRequest.of(pageNumber, pageSize);

        Boolean wanted = parseNeedsHuman(needsHuman);
        if (wanted == null) {
            // No payload filter: the pre-WIKI4AI-151 shape of this read, unchanged.
            Page<WorkItemCommentDTO> result = (kind == null)
                    ? workItemCommentRepository.findByWorkItemIdOrderByCreatedAtAscIdAsc(workItemId, pageable)
                    .map(this::convertToDTO)
                    : workItemCommentRepository.findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(
                            workItemId, normalizeKind(kind), pageable)
                    .map(this::convertToDTO);
            annotateSupersededBy(workItemId, result.getContent());
            annotateRetracted(workItemId, result.getContent());
            annotateApprovalStatus(workItemId, result.getContent());
            return result;
        }

        String kindFilter = (kind == null) ? WorkItemCommentContract.KIND_BLOCKER : normalizeKind(kind);
        if (!WorkItemCommentContract.KIND_BLOCKER.equals(kindFilter)) {
            // kind=decision AND needs_human=true: no comment can be both. Empty page.
            return Page.empty(pageable);
        }

        // One indexed read of the item's blockers, then whole-key matching on the
        // decoded payload. No LIKE, no new column, no new table.
        List<WorkItemCommentDTO> matching = workItemCommentRepository
                .findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(workItemId, kindFilter).stream()
                .filter(comment -> wanted.equals(needsHumanOf(comment)))
                .map(this::convertToDTO)
                .collect(Collectors.toList());
        annotateSupersededBy(workItemId, matching);
        annotateRetracted(workItemId, matching);
        annotateApprovalStatus(workItemId, matching);

        int from = Math.min(matching.size(), pageNumber * pageSize);
        int to = Math.min(matching.size(), from + pageSize);
        return new PageImpl<>(matching.subList(from, to), pageable, matching.size());
    }

    /**
     * One comment of one work item, in full (WIKI4AI-248).
     *
     * <h2>Why this read exists when {@code GET /comments} already returns bodies</h2>
     * It is not about size — a list page carries the whole {@code body} and the whole
     * {@code payload} today, and that was measured, not assumed. It is about
     * <i>addressing</i>: an agent that holds a comment id (from an inbox item, from
     * {@code supersededBy}, from {@code retractedBy}, from a link in a decision's
     * {@code applies_to}) had no way to read that one comment. It had to page through
     * the item's discussion, or shell out to a helper script, and neither is a read of
     * the resource it was holding. This is the target read: one call, one comment.
     *
     * <h2>The same DTO, not a second one</h2>
     * The response is the very {@link WorkItemCommentDTO} a list entry is, produced by
     * the same {@link #convertToDTO} and annotated by the same three annotate methods
     * the list applies ({@code supersededBy}, the WIKI4AI-217 retraction fields, the
     * WIKI4AI-240 approval fields). Two DTOs for one resource would mean two shapes of
     * the same thing drifting apart; there is one shape here, and the fields that are
     * decisions of another endpoint ({@code decisionStatus},
     * {@code supersededByDecision}) stay unset exactly as they do in a list, so the
     * JSON of a comment read this way is the JSON of that same comment in a page.
     *
     * <h2>Access is the list's access, unchanged</h2>
     * {@link WorkItemService#requireCommentAccess} is the door the list, {@code create},
     * {@code retract} and {@code decideApproval} all stand in: foreign private project
     * → <b>404</b> (existence is not revealed), foreign public project → <b>403</b>.
     * This read neither widens nor narrows it — a single comment is strictly less data
     * than the page that contains it, so a rule that lets the page through lets this
     * through, and anything stricter would let an agent read a comment by paging and
     * refuse it by id, which is a rule that leaks through its own inconsistency.
     *
     * <h2>A comment of another item is the same 404 as a comment that does not exist</h2>
     * The id is a path segment naming a resource, so naming something that is not there
     * is 404 — the {@code retract} precedent of step 4 of {@link #retract}, and not the
     * 422 of {@link #requireCommentOfThisWorkItem}, where the id sits in a payload. The
     * {@code workItemId} check is what makes the two answers <b>one</b> answer: the same
     * sentence, so a caller learns nothing about whether the id exists somewhere else.
     * That is the point — a distinguishable "it exists, just not here" would turn this
     * endpoint into an id oracle over other agents' private discussions.
     *
     * @param workItemId the item the caller addressed (path)
     * @param commentId  the comment to read (path)
     * @param username   authenticated principal name
     * @return the comment's DTO, whole {@code body} and whole {@code payload} included
     * @throws EntityNotFoundException the comment does not exist, or not on this item;
     *                                 or the item does not exist, or is in a foreign
     *                                 private project (404)
     * @throws AccessDeniedException   the item is in a public project the caller has no
     *                                 role in (403)
     */
    public WorkItemCommentDTO get(Long workItemId, Long commentId, String username) {
        // 1. Access — the list's door, so the two reads cannot disagree.
        workItemService.requireCommentAccess(workItemId, username);

        // 2. The target -> 404. One branch, one sentence, for "no such comment" and
        //    "such a comment, but not on this item".
        WorkItemComment comment = workItemCommentRepository.findById(commentId).orElse(null);
        if (comment == null || !workItemId.equals(comment.getWorkItemId())) {
            throw new EntityNotFoundException(
                    "Comment " + commentId + " does not exist on work item " + workItemId);
        }

        // 3. The same conversion and the same derived fields as a list entry.
        WorkItemCommentDTO dto = convertToDTO(comment);
        List<WorkItemCommentDTO> one = List.of(dto);
        annotateSupersededBy(workItemId, one);
        annotateRetracted(workItemId, one);
        annotateApprovalStatus(workItemId, one);
        return dto;
    }

    /**
     * Read one comment <b>by its id alone</b> — {@code GET /api/v1/comments/{id}}
     * (WIKI4AI-263).
     *
     * <h2>Why a second door to the same resource</h2>
     * A comment id is globally unique — one sequence for the whole table — but the only
     * read that addressed one comment was nested under its item
     * ({@code /work-items/{wid}/comments/{cid}}, WIKI4AI-248). An agent holding a comment
     * id from an inbox row, a {@code supersededBy}, a {@code decisionCommentId} or a
     * citation in text often does <b>not</b> hold the work item id, and guessing it is
     * not a read: the MyHood incident this answers spent an agent's run paging item
     * threads looking for a comment it already had the id of. The id alone is the
     * natural key of the resource; this is the door that addresses it that way.
     *
     * <h2>The same DTO, the same annotations, the same access rule</h2>
     * One shape on purpose, exactly as {@link #get}: {@link #convertToDTO} plus the three
     * annotate methods. Access is still {@link WorkItemService#requireCommentAccess} of
     * the comment's own item — foreign private project → <b>404</b>, foreign public
     * project → <b>403</b> — this read neither widens nor narrows it.
     *
     * <h2>No id oracle</h2>
     * The order of the two lookups is forced by the URL: the comment must be loaded to
     * learn which item guards it. That is safe only if both misses answer identically,
     * and they do: "no such comment" and "such a comment, behind an item you cannot see"
     * are the <b>same sentence</b>, so probing ids against this endpoint cannot
     * distinguish an id that exists in someone else's private project from an id that
     * exists nowhere. The 403 of a foreign <i>public</i> item stays a 403 — a public
     * item's existence is not a secret, and the nested door answers the same way.
     *
     * @param commentId the comment to read (path)
     * @param username  authenticated principal name
     * @return the comment's DTO, whole {@code body} and whole {@code payload} included
     * @throws EntityNotFoundException the comment does not exist, or lives on an item
     *                                 the caller cannot see at all (404)
     * @throws AccessDeniedException   the item is in a public project the caller has no
     *                                 role in (403)
     */
    public WorkItemCommentDTO getById(Long commentId, String username) {
        // 1. The target. A miss here and a miss behind an invisible item (step 2) must
        //    produce one sentence — see the javadoc.
        WorkItemComment comment = commentId == null ? null
                : workItemCommentRepository.findById(commentId).orElse(null);
        if (comment == null) {
            throw new EntityNotFoundException("Comment " + commentId + " does not exist");
        }

        // 2. Access — the nested door, run against the item this comment lives on. The
        //    EntityNotFoundException it throws names the ITEM, and the item id is not in
        //    this URL: letting that sentence out would confirm the comment exists and
        //    name its parent. Same fact, the flat sentence instead. AccessDeniedException
        //    (foreign public project) is not about existence and propagates unchanged.
        Long workItemId = comment.getWorkItemId();
        try {
            workItemService.requireCommentAccess(workItemId, username);
        } catch (jakarta.persistence.EntityNotFoundException hidden) {
            throw new EntityNotFoundException("Comment " + commentId + " does not exist");
        }

        // 3. The same conversion and the same derived fields as any other read.
        WorkItemCommentDTO dto = convertToDTO(comment);
        List<WorkItemCommentDTO> one = List.of(dto);
        annotateSupersededBy(workItemId, one);
        annotateRetracted(workItemId, one);
        annotateApprovalStatus(workItemId, one);
        return dto;
    }

    /** Every comment of one item, oldest first. Test and diagnostics helper. */
    public List<WorkItemCommentDTO> listAll(Long workItemId) {
        List<WorkItemCommentDTO> all = workItemCommentRepository
                .findByWorkItemIdOrderByCreatedAtAscIdAsc(workItemId).stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
        annotateSupersededBy(workItemId, all);
        annotateRetracted(workItemId, all);
        annotateApprovalStatus(workItemId, all);
        return all;
    }

    /** Whether an item has at least one comment of a kind (the lookup WIKI4AI-150 needs). */
    public boolean hasCommentOfKind(Long workItemId, String kind) {
        return workItemCommentRepository.existsByWorkItemIdAndKind(workItemId, normalizeKind(kind));
    }

    /**
     * The decision register of one work item (WIKI4AI-229): the card's „čo platí dnes“.
     *
     * <h2>What the feed is</h2>
     * The item's {@code decision} comments, oldest first, each annotated with the
     * derived {@code decisionStatus} — {@value #DECISION_STATUS_CURRENT} or
     * {@value #DECISION_STATUS_SUPERSEDED} — and, for a replaced one,
     * {@code supersededByDecision} naming its successor. Two exclusions make it a
     * register and not a transcript:
     * <ul>
     *   <li><b>retracted decisions are never in the feed</b> — a withdrawn decision is
     *   not what stands today; it stays in the audit of {@code GET /comments} with the
     *   WIKI4AI-217 fields. (Mutation target: remove this exclusion and the card's
     *   acceptance (a) test fails.)</li>
     *   <li>{@code current=true} additionally drops superseded ones, leaving exactly
     *   the decisions that stand right now — the agent-brief view the card's
     *   acceptance asks for. A chain A→B→C then yields exactly C.</li>
     * </ul>
     *
     * <h2>Why in memory, over one indexed read</h2>
     * The status is derived from payload keys of other comments, and the WIKI4AI-151/152
     * guards forbid pattern-matching the payload TEXT or even naming a derived query
     * after it. So this reads the item's decisions with the existing indexed query and
     * joins the two maps {@link #decisionSupersedeMap} and {@link #retractionMap}
     * already build — the same method as the {@code needs_human} filter, for the same
     * reason. Decisions per item are few; the read is bounded by them.
     *
     * <h2>The response shape</h2>
     * The same {@code Page<WorkItemCommentDTO>} envelope as {@code GET /comments} —
     * a new endpoint, so nothing existing changes; the two decision fields are set
     * <b>only here</b>, and the DTO's {@code NON_NULL} keeps them out of every other
     * read (D-85).
     *
     * @param current  optional filter: {@code "true"} keeps only
     *                 {@value #DECISION_STATUS_CURRENT}; {@code null}, blank or
     *                 {@code "false"} keeps every non-retracted decision. Any other
     *                 value is 400, the {@code needs_human} convention.
     * @param page     0-indexed page number
     * @param size     page size, clamped to 1..{@value #MAX_PAGE_SIZE}
     * @param username authenticated principal name
     */
    public Page<WorkItemCommentDTO> listDecisions(Long workItemId, String current,
                                                  int page, int size, String username) {
        workItemService.requireCommentAccess(workItemId, username);

        boolean onlyCurrent = parseCurrent(current);
        int pageSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        int pageNumber = Math.max(page, 0);
        Pageable pageable = PageRequest.of(pageNumber, pageSize);

        Map<Long, Long> supersededBy = decisionSupersedeMap(workItemId);
        Map<Long, Retraction> retractions = retractionMap(workItemId);

        List<WorkItemCommentDTO> feed = new ArrayList<>();
        for (WorkItemComment comment : workItemCommentRepository
                .findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(
                        workItemId, WorkItemCommentContract.KIND_DECISION)) {
            if (retractions.containsKey(comment.getId())) {
                // A retracted decision states nothing today. It is not annotated into
                // the feed at all — its audit lives in GET /comments, retracted: true.
                continue;
            }
            WorkItemCommentDTO dto = convertToDTO(comment);
            Long successor = supersededBy.get(comment.getId());
            if (successor != null) {
                dto.setDecisionStatus(DECISION_STATUS_SUPERSEDED);
                dto.setSupersededByDecision(successor);
                if (onlyCurrent) {
                    continue;
                }
            } else {
                dto.setDecisionStatus(DECISION_STATUS_CURRENT);
            }
            feed.add(dto);
        }

        int from = Math.min(feed.size(), pageNumber * pageSize);
        int to = Math.min(feed.size(), from + pageSize);
        return new PageImpl<>(feed.subList(from, to), pageable, feed.size());
    }

    /**
     * Parse the {@code current} query parameter of the decisions endpoint
     * (WIKI4AI-229) — the {@link #parseNeedsHuman} convention: read as a String, an
     * unknown value is 400 naming the parameter, absent/blank/{@code "false"} means
     * no narrowing.
     */
    private boolean parseCurrent(String current) {
        if (current == null || current.isBlank()) {
            return false;
        }
        String value = current.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(value)) {
            return true;
        }
        if ("false".equals(value)) {
            return false;
        }
        throw new BadRequestException("Invalid value for parameter 'current': '" + current
                + "'. Allowed values: true, false. current=true narrows the decision register"
                + " to the decisions that stand today (WIKI4AI-229).", "current");
    }

    // ── Validation helpers ────────────────────────────────────────────────────

    /**
     * {@code body} is required (V22: {@code body TEXT NOT NULL}). Missing or blank is
     * 400 — a required field of the request is absent — and deliberately not 422:
     * nothing about a payload contract has been evaluated yet, and a 422 here would
     * tell the client that its payload is the problem when the payload is not even
     * the field in question.
     */
    private String requireBody(WorkItemCommentRequestDTO dto) {
        if (dto == null || dto.getBody() == null || dto.getBody().isBlank()) {
            throw new BadRequestException("Comment body is required", "body");
        }
        return dto.getBody().trim();
    }

    /**
     * Normalize a kind value; an unknown value is 400, not a silent empty result and
     * not a 422. The kind is not part of a payload — it is the request naming which
     * rule set it wants to be checked against, and a request that names a rule set
     * this API does not have is malformed. Same shape as
     * {@code WorkItemService.normalizeStatus}.
     */
    private String normalizeKind(String kind) {
        if (kind == null || kind.isBlank()) {
            throw new BadRequestException("Comment kind is required. Allowed values: "
                    + allowedKinds(), "kind");
        }
        String value = kind.trim().toLowerCase(Locale.ROOT);
        if (!WorkItemCommentContract.isKnownKind(value)) {
            throw new BadRequestException("Unknown kind '" + kind + "'. Allowed values: "
                    + allowedKinds(), "kind");
        }
        return value;
    }

    private String allowedKinds() {
        return new TreeSet<>(WorkItemCommentContract.kinds()).stream().collect(Collectors.joining(", "));
    }

    /**
     * WIKI4AI-245: the three inbox-hygiene keys are optional on every kind, and the only
     * thing this refuses is a key whose value cannot be read as what its name says.
     * <p>
     * 400 and not 422, and the reasoning is the one this class already applies to
     * {@code body} and {@code kind}: the request asked for something this API can do, and
     * one of its fields is unreadable. A 422 would say "the payload breaks the contract of
     * its kind" when the kind is perfectly satisfied — {@code note} has no contract at all,
     * and a {@code note} carrying {@code "expires_at": "2026-13-45"} is exactly the case
     * the AC names. The rules themselves live in
     * {@link WorkItemCommentContract#hygieneFieldViolations(Map)}; this method only
     * decides what a violation costs.
     * <p>
     * WIKI4AI-248: the violation map is keyed by the payload key each message is about,
     * so the 400 body names {@code supersedes} (or {@code expires_at}, or
     * {@code resets_queue}) as the field to fix. The joined message is the same string
     * it always was.
     */
    private void requireHygieneKeys(Map<String, Object> payload) {
        Map<String, String> violations = WorkItemCommentContract.hygieneFieldViolations(payload);
        if (!violations.isEmpty()) {
            throw new BadRequestException("Invalid payload field: " + String.join("; ", violations.values()),
                    violations);
        }
    }

    /**
     * Parse the {@code needs_human} query parameter (WIKI4AI-151).
     * <p>
     * It is read as a {@link String} and validated here rather than declared as a
     * {@code Boolean} on the controller, so the failure names the parameter the client
     * actually typed ({@code needs_human}, snake_case, the name in the AC) instead of
     * the Java method parameter, and so the message states the allowed values. Same
     * shape as {@code WorkItemService.normalizeStatus}: an unknown filter value is 400,
     * never a silent empty result and never a 422 — nothing about a payload contract is
     * being evaluated, the request itself carries a value this API cannot filter on.
     *
     * @return {@link Boolean#TRUE} / {@link Boolean#FALSE}, or {@code null} when no
     *         filter was asked for (absent or blank — the convention every filter of
     *         this project uses)
     */
    private Boolean parseNeedsHuman(String needsHuman) {
        if (needsHuman == null || needsHuman.isBlank()) {
            return null;
        }
        String value = needsHuman.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(value)) {
            return Boolean.TRUE;
        }
        if ("false".equals(value)) {
            return Boolean.FALSE;
        }
        throw new BadRequestException("Invalid value for parameter 'needs_human': '" + needsHuman
                + "'. Allowed values: true, false. The filter applies to comments of kind 'blocker',"
                + " whose payload carries 'needs_human' as a JSON boolean (WIKI4AI-149).", "needs_human");
    }

    /**
     * The {@code needs_human} of one stored comment, decoded from its payload.
     *
     * @return the Boolean the payload carries, or {@code null} when the comment says
     *         nothing about it: no payload, no such key, or a value that is not a JSON
     *         boolean. Null matches neither filter — see
     *         {@link #list(Long, String, String, int, int, String)}.
     */
    private Boolean needsHumanOf(WorkItemComment comment) {
        Map<String, Object> payload = toMap(comment.getPayload());
        if (payload == null) {
            return null;
        }
        Object value = payload.get(NEEDS_HUMAN_FIELD);
        return (value instanceof Boolean flag) ? flag : null;
    }

    /**
     * The one rule of the contract that needs the actor registry: {@code handoff}
     * names the actor the work is being passed to, and a handoff to an actor who does
     * not exist is exactly the mistake that is otherwise invisible — the comment is
     * written, the item waits, nobody comes. So the handle must resolve to an actor
     * whose status is {@code active}, and the failure is 422 with the handle named in
     * the message, because the request was understood and its payload is what is
     * wrong.
     * <p>
     * A handle, not an id: {@code to_handle} is how actors name each other in prose
     * and prompts, and an id in a payload would be a second way to point at an actor
     * that this API does not otherwise use. Handles are stored normalized to lowercase
     * by {@code ActorService}, so the lookup normalizes the same way.
     * <p>
     * {@code paused} and {@code archived} actors are refused for the same reason:
     * handing work to an actor that is not taking work is the same silent stall.
     * <p>
     * <h2>The second condition of the same rule (WIKI4AI-174)</h2>
     * Existing and active is necessary but not sufficient. The {@code mention} stream
     * of the inbox (WIKI4AI-152) is scoped to the projects an actor has a row for in
     * {@code project_actors}, so a handoff to an active actor with no role in
     * <b>this item's project</b> is accepted, written, and never seen by the actor it
     * names — the identical silent stall WIKI4AI-149 refuses, one step later. It is
     * therefore refused by this same method, with the same status and the same shape of
     * message: the request was fully understood, and its payload names something that
     * cannot receive the work.
     * <p>
     * <b>Any role passes, including {@code viewer}.</b> A {@code viewer} may not write
     * a comment — that is the write rule of {@code WorkItemService.requireProjectWrite},
     * already applied to the author above — but receiving a handoff is not a write, it
     * is being named. Refusing a handoff <i>to</i> a viewer would mean an agent could
     * only ever pass work to actors who could have taken the item themselves, which is
     * not what a handoff is. Membership, not rank, is the condition here.
     * <p>
     * The inbox scoping of WIKI4AI-152 is not changed by this: the inbox stays as
     * strict as it was, and this method stops accepting handoffs that its own scoping
     * would silently drop.
     *
     * @param payload   the request payload, already contract-validated
     * @param projectId the project of the item being commented on, from the access
     *                  check that already loaded it
     * @throws CommentContractException 422: no such actor, an actor that is not
     *                  {@code active}, or an actor with no role in this project
     */
    private void requireHandoffTarget(Map<String, Object> payload, Long projectId) {
        Object raw = payload == null
                ? null
                : payload.get(WorkItemCommentContract.HANDOFF_TARGET_FIELD);
        String handle = ((String) raw).trim().toLowerCase(Locale.ROOT);

        Actor target = actorRepository.findByHandle(handle).orElse(null);
        if (target == null) {
            throw new CommentContractException(WorkItemCommentContract.KIND_HANDOFF, List.of(
                    "'" + WorkItemCommentContract.HANDOFF_TARGET_FIELD + "' names no known actor: '"
                            + handle + "'"));
        }
        if (!Actor.STATUS_ACTIVE.equals(target.getStatus())) {
            throw new CommentContractException(WorkItemCommentContract.KIND_HANDOFF, List.of(
                    "'" + WorkItemCommentContract.HANDOFF_TARGET_FIELD + "' names actor '" + handle
                            + "' whose status is '" + target.getStatus() + "'; a handoff needs an"
                            + " active actor"));
        }
        // WIKI4AI-174: active and existing, but with no row in project_actors this
        // actor's inbox never carries this project's streams — the handoff would be
        // filed where nobody reads it.
        if (projectActorService.getRole(projectId, target.getId()) == null) {
            throw new CommentContractException(WorkItemCommentContract.KIND_HANDOFF, List.of(
                    "'" + WorkItemCommentContract.HANDOFF_TARGET_FIELD + "' names actor '" + handle
                            + "' who is not a member of this project; the handoff would never reach them."
                            + " Add the actor to the project first: POST /api/v1/projects/" + projectId
                            + "/actors with {\"actorId\":" + target.getId() + ",\"role\":\"worker\"}"));
        }
    }

    /**
     * The WIKI4AI-243 rules of {@code supersedes_comment_id}, enforced the way the
     * handoff rules of the same payload are enforced — in the service, against the
     * decoded map, never in the schema:
     * <ul>
     *   <li>the value must be a positive number — a string id or a negative one is a
     *   payload that was understood and cannot be satisfied: <b>422</b>;</li>
     *   <li>a comment with that id must exist <b>on this work item</b>: <b>422</b>, the
     *   same status as naming an actor who does not exist. An id from another item is
     *   not a correction of this item's discussion. This is the rule
     *   {@link #requireCommentOfThisWorkItem} states once, shared with the
     *   {@code supersedes} array of WIKI4AI-245;</li>
     *   <li>the caller must be the author of the target: <b>403</b>. "Correct my own
     *   comment" is the whole of what this key authorizes; superseding somebody else's
     *   comment is not a payload mistake but a permission one, and the answer says so.
     *   A target whose author is null (the actor left the registry) can be superseded
     *   by nobody through this key.</li>
     * </ul>
     * Nothing is written to the target row — it is immutable and stays untouched. The
     * relation lives entirely in this new comment's payload and is derived again at
     * read time by {@link #supersedeMap}.
     */
    private void requireSupersedeTarget(Map<String, Object> payload, String kind,
                                        Long workItemId, Long authorActorId) {
        if (payload == null || !payload.containsKey(SUPERSEDES_FIELD)) {
            return;
        }
        Object raw = payload.get(SUPERSEDES_FIELD);
        long targetId;
        if (raw instanceof Number n && n.longValue() > 0) {
            targetId = n.longValue();
        } else {
            throw new CommentContractException(kind, List.of(
                    "'" + SUPERSEDES_FIELD + "' must be the positive numeric id of an existing comment"
                            + " on this work item; got: " + raw));
        }

        WorkItemComment target = requireCommentOfThisWorkItem(SUPERSEDES_FIELD, kind, workItemId, targetId);

        if (target.getAuthorActorId() == null) {
            throw new AccessDeniedException(
                    "Comment " + targetId + " has no author in the actor registry (the actor left it);"
                            + " it cannot be superseded through '" + SUPERSEDES_FIELD + "'.");
        }
        if (!target.getAuthorActorId().equals(authorActorId)) {
            throw new AccessDeniedException(
                    "Only the author of comment " + targetId + " (actor " + target.getAuthorActorId()
                            + ") may supersede it; this credential names actor " + authorActorId
                            + ". Comments are immutable and belong to their author — you can add your"
                            + " own comment disagreeing with it, but not replace it.");
        }
    }

    /**
     * The one rule both supersede keys share, stated once so the two keys cannot drift
     * into two different answers to one question: the id must name a comment that
     * <b>exists</b> and lives on <b>this</b> work item — otherwise <b>422</b>, the same
     * status as naming an actor who does not exist. An id from another item is not a
     * correction of this item's discussion, and an id naming nothing links a reader to
     * nothing; both are payloads the request cannot satisfy, which is what 422 means here.
     * Never 400 (the request was understood) and never silence (a stored row that hides
     * nothing is a promise the inbox then cannot keep).
     * <p>
     * WIKI4AI-243 ({@link #SUPERSEDES_FIELD}) has enforced this since its card;
     * WIKI4AI-245's {@code supersedes} array is checked through this method rather than
     * beside it, which is what the two-keys javadoc of
     * {@link WorkItemCommentContract#SUPERSEDES_LIST_FIELD} promises. What the keys do
     * <i>not</i> share stays with each caller: the author-or-403 rule of
     * {@link #requireSupersedeTarget} belongs to the single-id key alone, and the decision
     * key of WIKI4AI-229 adds its own kind rule.
     *
     * @return the target comment, so the caller can apply its own further rules to it
     */
    private WorkItemComment requireCommentOfThisWorkItem(String field, String kind,
                                                         Long workItemId, long targetId) {
        WorkItemComment target = workItemCommentRepository.findById(targetId).orElse(null);
        if (target == null || !workItemId.equals(target.getWorkItemId())) {
            throw new CommentContractException(kind, List.of(
                    "'" + field + "' names no comment on work item " + workItemId + ": "
                            + targetId + ". Supersede replaces a comment of the same work item."));
        }
        return target;
    }

    /**
     * WIKI4AI-245: every id in the {@code supersedes} array must name a comment of this
     * work item. The array's <i>shape</i> was already refused with 400 by
     * {@link #requireHygieneKeys}; what is decided here is whether it names things that
     * exist, and that is the same question WIKI4AI-243 asks of its single id — so it gets
     * the same answer, through the same method: a target that is missing or belongs to
     * another work item is <b>422</b>, never 400 and never quietly stored as a link to
     * nothing.
     * <p>
     * The author rule of 243 is deliberately not applied here. That key is "correct my own
     * comment" and its 403 is its card's; this array is the inbox-hygiene statement of the
     * card that added it, and adding a permission rule it never claimed would make the two
     * keys differ in more than their shape — which is the split this card exists to close.
     */
    private void requireSupersedesListTargets(Map<String, Object> payload, String kind, Long workItemId) {
        if (payload == null) {
            return;
        }
        Object value = payload.get(WorkItemCommentContract.SUPERSEDES_LIST_FIELD);
        if (!(value instanceof List<?> ids)) {
            return;
        }
        for (Object id : ids) {
            if (!(id instanceof Number n)) {
                // Unreachable: hygieneViolations() answered 400 for a non-numeric element
                // before this method ran. Guarded so an odd stored payload can never reach
                // a cast and turn a read of the write door into a 500.
                continue;
            }
            requireCommentOfThisWorkItem(WorkItemCommentContract.SUPERSEDES_LIST_FIELD,
                    kind, workItemId, n.longValue());
        }
    }

    /**
     * The WIKI4AI-229 rules of {@code supersedes_decision_id}, enforced where the other
     * payload-key rules live — in the service, against the decoded map, never in the
     * schema:
     * <ul>
     *   <li>the carrier must be a {@code decision} comment: the register relates
     *   decisions to decisions, and a {@code note} wearing the key would claim a
     *   replacement it cannot appear as in the feed — <b>422</b>;</li>
     *   <li>the value must be a positive number — <b>422</b>, the same shape as the
     *   supersede key of WIKI4AI-243;</li>
     *   <li>the target must exist, live <b>on this work item</b>, and be a
     *   {@code decision} comment — <b>422</b>: naming something that is not a decision
     *   of this item is a payload the request cannot satisfy; this is also what makes
     *   a self-supersede impossible — the row the payload would point at does not
     *   exist while the payload is being written;</li>
     *   <li>the target's supersede chain must not already loop — <b>422</b>, see
     *   {@link #requireNoDecisionCycle};</li>
     *   <li>the caller must be the author of the target <b>or an ADMIN user</b> —
     *   <b>403</b>. This is the one rule where the decision register deliberately
     *   differs from {@link #SUPERSEDES_FIELD}: a director's decision (D-xx) is
     *   corrected by whoever owns the registry, not only by whoever wrote it — the
     *   card's ADR-#577 story is exactly a valid-looking decision nobody's author could
     *   retire. A target whose author left the registry is supersedeable by ADMIN only.</li>
     * </ul>
     * Nothing is written to the target row; the relation lives in the successor's
     * payload and is derived again by {@link #decisionSupersedeMap}.
     */
    private void requireSupersedeDecisionTarget(Map<String, Object> payload, String kind,
                                                Long workItemId, Long authorActorId, String username) {
        if (payload == null || !payload.containsKey(SUPERSEDES_DECISION_FIELD)) {
            return;
        }
        if (!WorkItemCommentContract.KIND_DECISION.equals(kind)) {
            throw new CommentContractException(kind, List.of(
                    "'" + SUPERSEDES_DECISION_FIELD + "' may only be carried by a comment of kind"
                            + " 'decision': a decision is replaced by its successor decision, and only"
                            + " the successor appears in the register. This comment is kind '" + kind + "'."));
        }
        Object raw = payload.get(SUPERSEDES_DECISION_FIELD);
        long targetId;
        if (raw instanceof Number n && n.longValue() > 0) {
            targetId = n.longValue();
        } else {
            throw new CommentContractException(kind, List.of(
                    "'" + SUPERSEDES_DECISION_FIELD + "' must be the positive numeric id of an existing"
                            + " decision comment on this work item; got: " + raw));
        }

        WorkItemComment target = workItemCommentRepository.findById(targetId).orElse(null);
        if (target == null || !workItemId.equals(target.getWorkItemId())
                || !WorkItemCommentContract.KIND_DECISION.equals(target.getKind())) {
            throw new CommentContractException(kind, List.of(
                    "'" + SUPERSEDES_DECISION_FIELD + "' names no decision comment on work item "
                            + workItemId + ": " + targetId + ". A decision replaces an earlier decision"
                            + " of the same work item."));
        }

        User user = resolveUser(username);
        boolean admin = effectiveAdmin.mayActAsAdmin(user);
        if (!admin && (target.getAuthorActorId() == null
                || !target.getAuthorActorId().equals(authorActorId))) {
            throw new AccessDeniedException(
                    "Only the author of decision " + targetId
                            + (target.getAuthorActorId() == null ? " (whose author left the registry)"
                                                                 : " (actor " + target.getAuthorActorId() + ")")
                            + " or an ADMIN user may supersede it; this credential names actor "
                            + authorActorId + ". You may record your own decision disagreeing with it"
                            + " (without the key), but not replace somebody else's.");
        }

        // Last, once the caller is known to be allowed to touch the target at all:
        // the chain it is attaching to must stay a chain.
        requireNoDecisionCycle(kind, workItemId, targetId);
    }

    /**
     * The cycle rule of the decision register (WIKI4AI-229): a supersede chain must
     * keep the shape of a chain, because the register's whole promise — „čo platí
     * dnes“ — is the <i>terminal</i> of the chain. A cyclic chain has no terminal,
     * so a register wearing one could not answer the only question it exists for.
     *
     * <h2>Why this door cannot build a cycle, and what the walk is for</h2>
     * Every payload key names an <b>existing</b> comment (checked by
     * {@link #requireSupersedeDecisionTarget} before this method runs), so every
     * stored link runs from an older row to a newer one and the relation is a DAG
     * by construction: the new comment has no outgoing link while it validates, so
     * no payload through this door closes a loop. The walk is the backstop for data
     * that did not come through this door — a hand-edited row, a future write path
     * — exactly as V30's {@code chk_wic_no_self_dependency} is the backstop for
     * {@code work_item_changes}, and it is what lets the card state the rule
     * („cyklus v reťazci → 422“) instead of relying on an accident of id ordering.
     *
     * <h2>The walk</h2>
     * Follow the forward relation ({@link #decisionSupersedeMap}: replaced →
     * replacement, newest wins) from the target with a visited set. Reaching a
     * terminal accepts the write; revisiting a node means the target's chain
     * already loops — <b>422</b>, naming the loop, storing nothing. A legitimate
     * correction never trips it: chains and competing corrections (two successors
     * of one target) are trees, not loops.
     */
    private void requireNoDecisionCycle(String kind, Long workItemId, long targetId) {
        Map<Long, Long> successors = decisionSupersedeMap(workItemId);
        Set<Long> visited = new HashSet<>();
        List<Long> path = new ArrayList<>();
        long cursor = targetId;
        while (visited.add(cursor)) {
            path.add(cursor);
            Long next = successors.get(cursor);
            if (next == null) {
                return;
            }
            cursor = next;
        }
        path.add(cursor);
        throw new CommentContractException(kind, List.of(
                "'" + SUPERSEDES_DECISION_FIELD + "' would attach to a supersede chain that loops back"
                        + " on itself (" + path.stream().map(String::valueOf)
                            .collect(Collectors.joining(" → "))
                        + "). A cyclic chain has no terminal, so the register could not say which"
                        + " decision stands today. The existing links are left untouched and this"
                        + " decision was not stored."));
    }

    /**
     * The supersede relation of one work item: replaced comment id → id of the comment
     * that replaces it. One indexed read of the item's comments (the same read the
     * unfiltered list performs), then whole-key matching on the decoded payload JSON —
     * the same method WIKI4AI-151 used for {@code needs_human}, and for the same
     * reason: the payload TEXT is never pattern-matched, and the guard tests of
     * WIKI4AI-151/152 forbid even a derived query named after the payload. The scan
     * therefore rides an existing derived query and filters in memory.
     * <p>
     * If several comments supersede the same target, the one with the highest id (the
     * newest) wins. The stream is append-only and nothing refuses a second correction;
     * the newest statement is the one a reader of the discussion wants pointed at.
     */
    private Map<Long, Long> supersedeMap(Long workItemId) {
        Map<Long, Long> map = new HashMap<>();
        for (WorkItemComment comment : workItemCommentRepository
                .findByWorkItemIdOrderByCreatedAtAscIdAsc(workItemId)) {
            if (comment.getPayload() == null) {
                continue;
            }
            Map<String, Object> payload = toMap(comment.getPayload());
            if (payload == null) {
                continue;
            }
            Object raw = payload.get(SUPERSEDES_FIELD);
            if (raw instanceof Number n && n.longValue() > 0) {
                map.merge(n.longValue(), comment.getId(), Math::max);
            }
        }
        return map;
    }

    /**
     * The decision register's replacement relation (WIKI4AI-229): replaced decision
     * id → id of the decision that replaces it. One read of the item's comments (the
     * same derived query {@link #supersedeMap} and {@link #retractionMap} ride), then
     * whole-key matching on the decoded payload JSON — the payload TEXT is never
     * pattern-matched and the WIKI4AI-151/152 guards forbid even a derived query named
     * after it, so the scan filters in memory.
     * <p>
     * Newest wins when several decisions supersede the same target (highest id), the
     * same rule {@link #supersedeMap} applies. Chains are not flattened: A→B→C leaves
     * A pointing at B and B pointing at C, and the {@code current} filter of
     * {@link #listDecisions} then reports exactly C — every link is derived, so a
     * broken link would show as two current decisions, which is what the chain test
     * of the card pins.
     */
    private Map<Long, Long> decisionSupersedeMap(Long workItemId) {
        Map<Long, Long> map = new HashMap<>();
        for (WorkItemComment comment : workItemCommentRepository
                .findByWorkItemIdOrderByCreatedAtAscIdAsc(workItemId)) {
            if (comment.getPayload() == null) {
                continue;
            }
            Map<String, Object> payload = toMap(comment.getPayload());
            if (payload == null) {
                continue;
            }
            Object raw = payload.get(SUPERSEDES_DECISION_FIELD);
            if (raw instanceof Number n && n.longValue() > 0) {
                map.merge(n.longValue(), comment.getId(), Math::max);
            }
        }
        return map;
    }

    /**
     * Fill the added {@code supersededBy} field of the given DTOs (WIKI4AI-243). A DTO
     * nobody replaced keeps the field null, and the DTO's {@code NON_NULL} inclusion
     * keeps it out of the JSON — the read response of every comment that was never
     * superseded is exactly what it was before this story.
     */
    private void annotateSupersededBy(Long workItemId, List<WorkItemCommentDTO> dtos) {
        if (dtos.isEmpty()) {
            return;
        }
        Map<Long, Long> supersededBy = supersedeMap(workItemId);
        if (supersededBy.isEmpty()) {
            return;
        }
        for (WorkItemCommentDTO dto : dtos) {
            dto.setSupersededBy(supersededBy.get(dto.getId()));
        }
    }

    // ── Retraction (WIKI4AI-217) ──────────────────────────────────────────────

    /**
     * What a retraction records about one target comment: the id of the retraction
     * comment and the reason it carries. The highest retraction comment id wins when
     * several retractions name the same target — the same "newest statement wins"
     * rule {@link #supersedeMap} applies to supersede.
     */
    private record Retraction(Long retractionCommentId, String reason) {
    }

    /**
     * {@code retracts_comment_id} is written exclusively by {@link #retract}. A
     * caller that puts the key in a {@code create} payload is understood perfectly —
     * and refused: retraction changes what every other reader's inbox shows, so it
     * cannot be smuggled into an ordinary comment write that skips the author-or-admin
     * check and the idempotency rule. 422, the status of a payload that was parsed
     * and cannot be satisfied, naming the door that does write it.
     */
    private void refuseHandwrittenRetractionKey(Map<String, Object> payload, String kind) {
        if (payload == null || !payload.containsKey(RETRACTS_FIELD)) {
            return;
        }
        throw new CommentContractException(kind, List.of(
                "'" + RETRACTS_FIELD + "' is not a payload key a caller may write. A retraction is"
                        + " recorded by POST /api/v1/work-items/{workItemId}/comments/{commentId}/retract"
                        + " with a 'reason'; that endpoint enforces author-or-admin and appends the"
                        + " retraction comment itself."));
    }

    /**
     * The retraction relation of one work item: retracted comment id → its
     * retraction. One read of the item's comments (the same derived query the list
     * and {@link #supersedeMap} use), then whole-key matching on the decoded payload
     * JSON — the payload TEXT is never pattern-matched, and the inbox guards forbid
     * even a derived query named after it. The scan rides an existing query and
     * filters in memory.
     */
    private Map<Long, Retraction> retractionMap(Long workItemId) {
        Map<Long, Retraction> map = new HashMap<>();
        for (WorkItemComment comment : workItemCommentRepository
                .findByWorkItemIdOrderByCreatedAtAscIdAsc(workItemId)) {
            if (comment.getPayload() == null) {
                continue;
            }
            Map<String, Object> payload = toMap(comment.getPayload());
            if (payload == null) {
                continue;
            }
            Object raw = payload.get(RETRACTS_FIELD);
            if (raw instanceof Number n && n.longValue() > 0) {
                map.merge(n.longValue(), new Retraction(comment.getId(), reasonOf(payload)),
                        (older, newer) -> older.retractionCommentId() >= newer.retractionCommentId()
                                ? older : newer);
            }
        }
        return map;
    }

    /** The reason a retraction payload carries; null when it states none. */
    private String reasonOf(Map<String, Object> payload) {
        Object value = payload.get(RETRACTION_REASON_FIELD);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    /**
     * Fill the added retraction fields of the given DTOs (WIKI4AI-217). A DTO nobody
     * retracted keeps all three fields null, and the DTO's {@code NON_NULL} inclusion
     * keeps them out of the JSON — the read response of every comment that was never
     * retracted is exactly what it was before this story (D-85).
     */
    private void annotateRetracted(Long workItemId, List<WorkItemCommentDTO> dtos) {
        if (dtos.isEmpty()) {
            return;
        }
        Map<Long, Retraction> retractions = retractionMap(workItemId);
        if (retractions.isEmpty()) {
            return;
        }
        for (WorkItemCommentDTO dto : dtos) {
            Retraction retraction = retractions.get(dto.getId());
            if (retraction != null) {
                applyRetraction(dto, retraction);
            }
        }
    }

    /** The three added fields of one retracted DTO. Never touches the target row. */
    private void applyRetraction(WorkItemCommentDTO dto, Retraction retraction) {
        dto.setRetracted(Boolean.TRUE);
        dto.setRetractedBy(retraction.retractionCommentId());
        dto.setRetractionReason(retraction.reason());
    }

    /** The user behind the credential, or null — the shape every service here uses. */
    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Payload as JSON TEXT — the same arrangement {@code work_items.labels} uses for
     * its list. Serialised with the application's own {@link ObjectMapper}, so the
     * escaping is the escaping JSON needs. An empty map is stored as null: it carries
     * nothing, and null is the value that means "no payload".
     */
    private String toJson(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            // The comment itself is valid and was accepted; losing its optional
            // detail must not turn a 201 into a 500.
            log.warn("Could not serialise the payload of a work item comment; storing it without one: {}",
                    e.getMessage());
            return null;
        }
    }

    /**
     * The stored JSON TEXT parsed back into the map the DTO carries. Null stays null.
     * A value that is not JSON cannot be represented as a {@code Map<String,Object>}
     * — it can only be written by hand, outside this service — so it is reported in
     * the log and read as no payload rather than failing the read.
     */
    /**
     * WIKI4AI-230 part 5b: the change a review verdict points at, or null when the
     * verdict reviews the item as a whole.
     */
    private Long requireReviewChangeTarget(Map<String, Object> payload, String kind, Long workItemId) {
        if (!WorkItemCommentContract.KIND_REVIEW.equals(kind) || payload == null) {
            return null;
        }
        Object value = payload.get(WorkItemCommentContract.REVIEW_CHANGE_FIELD);
        if (value == null) {
            return null;
        }
        // The contract already typed it as a positive number; this is the other half —
        // the number has to name a change of THIS item. A verdict about someone else's
        // change would clear a gate nobody reviewed.
        long changeId = ((Number) value).longValue();
        if (!changeService.isChangeOf(workItemId, changeId)) {
            throw new CommentContractException(kind, List.of(
                    "'" + WorkItemCommentContract.REVIEW_CHANGE_FIELD + "' names no change of work item "
                            + workItemId + ". Register the change first (POST /api/v1/work-items/"
                            + workItemId + "/changes), or drop the key to review the item as a whole."));
        }
        return changeId;
    }

    /**
     * WIKI4AI-230 part 5b: change id -> the verdict last written for it on this item.
     *
     * <p>Only a review that names its change can clear that change's gate. A verdict
     * without {@code change_id} is a review of the item as a whole and deliberately
     * clears nothing: attaching it to every open change would let one "ok" approve work
     * nobody looked at, which is the failure the merge gate exists to prevent.
     */
    private Map<Long, ReviewVerdict> reviewVerdicts(Long workItemId) {
        Map<Long, ReviewVerdict> verdicts = new LinkedHashMap<>();
        for (WorkItemComment comment : workItemCommentRepository
                .findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(
                        workItemId, WorkItemCommentContract.KIND_REVIEW)) {
            Map<String, Object> payload = toMap(comment.getPayload());
            if (payload == null) {
                continue;
            }
            Object change = payload.get(WorkItemCommentContract.REVIEW_CHANGE_FIELD);
            if (!(change instanceof Number n)) {
                continue;
            }
            Object verdict = payload.get(WorkItemCommentContract.REVIEW_VERDICT_FIELD);
            verdicts.put(n.longValue(), ReviewVerdict.fromCommentValue(
                    verdict == null ? null : String.valueOf(verdict)));
        }
        return verdicts;
    }


    private Map<String, Object> toMap(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(payload, PAYLOAD_TYPE);
        } catch (Exception e) {
            log.warn("Stored comment payload is not JSON; reporting it as absent: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Resolve the question a decision answers (WIKI4AI-246).
     *
     * <p>Returns {@code null} for every kind that is not a decision and for a decision
     * that does not carry the key — answering is optional, and the overwhelming majority
     * of decisions answer nothing. When the key is there it has to name a real question
     * on the same work item: an answer that points at a note, at another item's
     * question, or at nothing at all would leave the open-questions list wrong, which is
     * the only thing the kind exists for.
     */
    private Long resolveAnsweredQuestion(Long workItemId, String kind, Map<String, Object> payload) {
        if (!WorkItemCommentContract.KIND_DECISION.equals(kind) || payload == null) {
            return null;
        }
        Object raw = payload.get(ANSWERS_QUESTION_FIELD);
        if (raw == null) {
            return null;
        }
        long targetId;
        if (raw instanceof Number n && n.longValue() > 0) {
            targetId = n.longValue();
        } else {
            throw new CommentContractException(kind, List.of(
                    "'" + ANSWERS_QUESTION_FIELD + "' must be the positive numeric id of an existing"
                            + " question comment on this work item; got: " + raw));
        }
        WorkItemComment target = workItemCommentRepository.findById(targetId).orElse(null);
        if (target == null || !workItemId.equals(target.getWorkItemId())
                || !WorkItemCommentContract.KIND_QUESTION.equals(target.getKind())) {
            throw new CommentContractException(kind, List.of(
                    "'" + ANSWERS_QUESTION_FIELD + "' names no question comment on work item "
                            + workItemId + ": " + targetId + ". A decision answers a question of the"
                            + " same work item; anything else is a dangling answer."));
        }
        return targetId;
    }

    /**
     * The questions a project is sitting on (WIKI4AI-246), newest rule first: blocking
     * ones, then by how soon the deadline bites, then by when they were asked.
     *
     * <p>Two queries regardless of how many items or questions the project has — one for
     * the questions, one for their answers. That is deliberate: the acceptance criterion
     * is that the director sees everything open in one call, and a per-item loop would
     * make the call cost as much as the project is large.
     *
     * <p>{@code state} is {@code open} (the default — the list a reader actually needs),
     * {@code answered}, or {@code all}. Anything else is a 400 naming the three, because
     * a typo in a filter that silently returns everything is worse than a refusal.
     */
    public List<ProjectQuestionDTO> listProjectQuestions(Long projectId, String state) {
        String wanted = (state == null || state.isBlank()) ? "open" : state.trim().toLowerCase();
        if (!List.of("open", "answered", "all").contains(wanted)) {
            throw new BadRequestException("Invalid value for parameter 'state': '" + state
                    + "'. Allowed values: open, answered, all.", "state");
        }

        List<Long> itemIds = workItemRepository.findByProjectIdOrderByCreatedAtDesc(projectId)
                .stream().map(WorkItem::getId).toList();
        if (itemIds.isEmpty()) {
            return List.of();
        }

        List<WorkItemComment> questions = workItemCommentRepository
                .findByWorkItemIdInAndKindOrderByCreatedAtAscIdAsc(
                        itemIds, WorkItemCommentContract.KIND_QUESTION);
        if (questions.isEmpty()) {
            return List.of();
        }

        List<Long> questionIds = questions.stream().map(WorkItemComment::getId).toList();
        Map<Long, WorkItemComment> answerByQuestion = workItemCommentRepository
                .findByKindAndAnswersQuestionIdIn(WorkItemCommentContract.KIND_DECISION, questionIds)
                .stream()
                .collect(java.util.stream.Collectors.toMap(
                        WorkItemComment::getAnswersQuestionId, a -> a, (x, y) -> x));

        List<ProjectQuestionDTO> out = new ArrayList<>();
        for (WorkItemComment question : questions) {
            WorkItemComment answer = answerByQuestion.get(question.getId());
            boolean isAnswered = answer != null;
            if ("open".equals(wanted) && isAnswered) {
                continue;
            }
            if ("answered".equals(wanted) && !isAnswered) {
                continue;
            }
            Map<String, Object> payload = toMap(question.getPayload());
            String deadlineText = text(payload, WorkItemCommentContract.QUESTION_DEADLINE_FIELD);
            java.time.Instant bitesAt = Deadlines.parse(deadlineText);
            out.add(ProjectQuestionDTO.builder()
                    .id(question.getId())
                    .workItemId(question.getWorkItemId())
                    .body(question.getBody())
                    .blocking(Boolean.TRUE.equals(payload == null ? null
                            : payload.get(WorkItemCommentContract.QUESTION_BLOCKING_FIELD)))
                    .deadline(deadlineText)
                    .deadlinePassed(bitesAt != null && java.time.Instant.now().isAfter(bitesAt))
                    .defaultIfNoAnswer(text(payload, WorkItemCommentContract.QUESTION_DEFAULT_FIELD))
                    .options(payload == null ? null
                            : payload.get(WorkItemCommentContract.QUESTION_OPTIONS_FIELD) instanceof List<?> list
                                    ? list : null)
                    .recommended(text(payload, WorkItemCommentContract.QUESTION_RECOMMENDED_FIELD))
                    .answered(isAnswered)
                    .answeredByCommentId(isAnswered ? answer.getId() : null)
                    .createdAt(question.getCreatedAt())
                    .waitingMs(waitedMs(question.getCreatedAt(),
                            isAnswered ? answer.getCreatedAt() : null))
                    .build());
        }

        // blocking first, then the deadline that bites soonest, then the oldest question.
        // A question with no parseable deadline sorts last: it is the one that cannot
        // expire, and pretending it expired today would be inventing a fact.
        out.sort(java.util.Comparator
                .comparingInt((ProjectQuestionDTO q) -> q.isBlocking() ? 0 : 1)
                .thenComparing(q -> deadlineSortKey(q.getDeadline()),
                        java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                .thenComparing(ProjectQuestionDTO::getCreatedAt));
        return out;
    }

    /**
     * The host-change approvals a project is sitting on (WIKI4AI-238), the sibling of
     * {@link #listProjectQuestions} and built to the same shape on purpose: the card's
     * acceptance is that every place where an agent waits on a human is visible as an
     * <b>awaiting decision</b> in one call, and two waiting kinds read through two
     * different shapes is how one of them gets forgotten.
     *
     * <p>Two queries regardless of how many items the project has — one for the requests,
     * one for the decisions keyed to them — and the decision rule is the very collector
     * the comment endpoint runs, so a request cannot read {@code approved} on one door
     * and stay {@code pending} on the other.
     *
     * <p>{@code state} is {@code pending} (the default — the list the decider actually
     * needs), {@code decided}, or {@code all}. Anything else is a 400 naming the three,
     * the same refusal {@code listProjectQuestions} gives: a typo in a filter that
     * silently returns everything is worse than a refusal.
     */
    public List<ProjectApprovalDTO> listProjectApprovals(Long projectId, String state) {
        String wanted = (state == null || state.isBlank()) ? "pending" : state.trim().toLowerCase();
        if (!List.of("pending", "decided", "all").contains(wanted)) {
            throw new BadRequestException("Invalid value for parameter 'state': '" + state
                    + "'. Allowed values: pending, decided, all.", "state");
        }

        List<Long> itemIds = workItemRepository.findByProjectIdOrderByCreatedAtDesc(projectId)
                .stream().map(WorkItem::getId).toList();
        if (itemIds.isEmpty()) {
            return List.of();
        }

        List<WorkItemComment> requests = workItemCommentRepository
                .findByWorkItemIdInAndKindOrderByCreatedAtAscIdAsc(
                        itemIds, WorkItemComment.KIND_APPROVAL_REQUEST);
        if (requests.isEmpty()) {
            return List.of();
        }

        Map<Long, ApprovalDecision> decisions = approvalDecisionMapForItems(itemIds);

        List<ProjectApprovalDTO> out = new ArrayList<>();
        for (WorkItemComment request : requests) {
            ApprovalDecision decision = decisions.get(request.getId());
            boolean isDecided = decision != null;
            if ("pending".equals(wanted) && isDecided) {
                continue;
            }
            if ("decided".equals(wanted) && !isDecided) {
                continue;
            }
            Map<String, Object> payload = toMap(request.getPayload());
            out.add(ProjectApprovalDTO.builder()
                    .id(request.getId())
                    .workItemId(request.getWorkItemId())
                    .body(request.getBody())
                    .host(text(payload, "host"))
                    .command(text(payload, "command"))
                    .reason(text(payload, "reason"))
                    .risk(text(payload, "risk"))
                    .rollback(text(payload, "rollback"))
                    .verification(text(payload, "verification"))
                    .patch(text(payload, "patch"))
                    // WIKI4AI-238: the optional deadline as written; the escalation
                    // gate reads it through the same Deadlines.parse the question
                    // list uses, and this row carries it verbatim so a reader sees
                    // the same string the asker wrote.
                    .deadline(text(payload, WorkItemCommentContract.QUESTION_DEADLINE_FIELD))
                    .status(isDecided ? decision.outcome() : "pending")
                    .decisionCommentId(isDecided ? decision.decisionCommentId() : null)
                    .decisionReason(isDecided ? decision.reason() : null)
                    .decidedByActorId(isDecided ? decision.deciderActorId() : null)
                    .decidedAt(isDecided ? decision.decidedAt() : null)
                    .autoResolved(isDecided && decision.autoResolved())
                    .createdAt(request.getCreatedAt())
                    .waitingMs(waitedMs(request.getCreatedAt(),
                            isDecided ? decision.decidedAt() : null))
                    .build());
        }

        // The waiting ones first — the list is read to find what to decide — then the
        // oldest request. Same "who waits, first" logic the question list applies to
        // blocking; an approval is always blocking, so its status carries the ranking.
        out.sort(java.util.Comparator
                .comparingInt((ProjectApprovalDTO a) -> "pending".equals(a.getStatus()) ? 0 : 1)
                .thenComparing(ProjectApprovalDTO::getCreatedAt));
        return out;
    }

    private static String text(Map<String, Object> payload, String key) {
        Object v = payload == null ? null : payload.get(key);
        return v instanceof String s ? s : null;
    }

    /**
     * The one wait-time rule of WIKI4AI-238, shared by both waiting lists so a question
     * and an approval cannot measure "how long it waited" differently.
     *
     * <p>From the instant the request/question comment was written to {@code endedAt} —
     * the instant the decision/answer comment was written — or, when nothing answered it
     * yet, to the server clock's now: the row still waits, and an elapsed deadline never
     * answers anything (the decision of MR !129), so it never ends the wait either.
     *
     * <p>Both endpoints are naive UTC instants ({@link com.wiki4ai.util.Times} is the one
     * place that says so) and the difference is a duration, so the result carries no
     * zone. Clamped at 0: a decision stamped before its request is clock skew, and a
     * negative wait would be a number no reader can use.
     */
    private long waitedMs(java.time.LocalDateTime askedAt, java.time.LocalDateTime endedAt) {
        if (askedAt == null) {
            return 0L;
        }
        java.time.Instant end = endedAt != null
                ? endedAt.toInstant(java.time.ZoneOffset.UTC)
                : clock.instant();
        return Math.max(0L,
                java.time.Duration.between(askedAt.toInstant(java.time.ZoneOffset.UTC), end).toMillis());
    }

    /**
     * The one deadline reader (WIKI4AI-246): the sort key and the expiry flag are the
     * same parse, so a row cannot sort as future and expire in the same response.
     */
    private static java.time.Instant deadlineSortKey(String deadline) {
        return Deadlines.parse(deadline);
    }

    private WorkItemCommentDTO convertToDTO(WorkItemComment comment) {
        Map<String, Object> payload = toMap(comment.getPayload());
        return WorkItemCommentDTO.builder()
                .id(comment.getId())
                .workItemId(comment.getWorkItemId())
                .authorActorId(comment.getAuthorActorId())
                .kind(comment.getKind())
                .body(comment.getBody())
                .payload(payload == null ? null : new LinkedHashMap<>(payload))
                .createdAt(comment.getCreatedAt())
                .answersQuestionId(comment.getAnswersQuestionId())
                .build();
    }
}
