package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * One host-change request a project is sitting on (WIKI4AI-238).
 *
 * <p>The sibling of {@link ProjectQuestionDTO}, and it exists for the same reason the
 * question list exists: the acceptance of WIKI4AI-238 is that a waiting agent is visible
 * as an <b>awaiting decision</b> in one call. Without this row, the open questions of a
 * project have a list and its open approvals have nothing — the reader would have to walk
 * every item's comments and re-derive {@code approvalStatus} itself, which is exactly the
 * reading WIKI4AI-240 put behind the comment endpoint and WIKI4AI-238 surfaces per project.
 *
 * <p>The six contract fields of WIKI4AI-240 are carried verbatim: the decider decides from
 * this row alone, without opening the item. {@code status} is the same derived value the
 * comment endpoint reports — {@code pending} until a decision door has spoken, then
 * {@code approved} or {@code denied} — derived from the decision comment keyed by
 * {@code approval_request_comment_id}, never stored on the request. The request row is
 * immutable; this is a read model, not a second copy of the truth.
 */
@Data
@Builder
public class ProjectApprovalDTO {

    private Long id;
    private Long workItemId;
    private String body;

    /** The six required fields of the {@code approval_request} contract, as written. */
    private String host;
    private String command;
    private String reason;
    private String risk;
    private String rollback;
    private String verification;

    /** The optional {@code patch} of the contract; null when the request carried none. */
    private String patch;

    /**
     * WIKI4AI-238 (D-100): the optional {@code deadline} of the request, carried
     * verbatim as written — the same key and the same accepted shapes as a
     * {@code question} deadline (WIKI4AI-246). Null when the request named none,
     * which means no explicit deadline and the project's escalation budget decides
     * when the request also becomes the owner's problem. A written deadline only
     * ever flags; it never decides anything by itself.
     */
    private String deadline;

    /**
     * {@code pending} — the agent is waiting; {@code approved} / {@code denied} — a human
     * actor decided. Derived at read time by the same map the comment endpoint uses, so a
     * request cannot read {@code approved} on one door and stay {@code pending} on the
     * other.
     */
    private String status;

    /** The decision comment, when one exists — the audit of who decided and when. */
    private Long decisionCommentId;

    /** The {@code why} of that decision, when one exists. */
    private String decisionReason;

    /** The actor who decided, when one exists. Never the author of the request (WIKI4AI-240). */
    private Long decidedByActorId;

    /**
     * WIKI4AI-238: when the decision comment was written — the other half of the
     * wait the card's metric asks for ("čas čakania agentov na rozhodnutia").
     * Absent while the request is pending.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Čas rozhodnutia o žiadosti (WIKI4AI-238 metrika); neprítomné, kým čaká")
    private LocalDateTime decidedAt;

    /**
     * WIKI4AI-238: true when the decision was made by the project's automatic
     * approval policy rather than by a human — the audit marker the card demands
     * ("výsledok sa zapíše ako auto-resolved s dôvodom"). Only present on decided
     * rows; a human decision reads {@code false}.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Rozhodla automatická politika projektu (WIKI4AI-238)? len pri rozhodnutých rows")
    private Boolean autoResolved;

    private LocalDateTime createdAt;

    /**
     * WIKI4AI-238, the wait-time metric. How long this request has been waiting for a
     * decision, in whole milliseconds. The definition, exactly:
     * <ul>
     *   <li><b>still waiting</b> ({@code status=pending}): from {@code createdAt} of the
     *   request comment to the instant the list was read — the row <em>still waits</em>
     *   and the number grows with every read. An elapsed deadline changes only who is
     *   told, never whether the request is decided (the decision of MR !129), so a
     *   past-deadline request is still {@code pending} and still counted;</li>
     *   <li><b>decided</b> ({@code approved} / {@code denied}): from {@code createdAt} of
     *   the request comment to {@code createdAt} of the decision comment that answered it
     *   — the wait that actually cost the agent, frozen at the moment of decision.</li>
     * </ul>
     * Both endpoints are UTC instants (the DB holds naive UTC, see {@link Times}); their
     * difference is a duration and carries no zone. Clamped at 0: a decision stamped
     * before its request is clock skew, not a negative wait. Summing this field over the
     * rows is the card's aggregate — how many hours of agent work the waiting cost.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Čas čakania na rozhodnutie v ms: pending = createdAt->okamih čítania (stále "
                    + "čaká; uplynutý deadline nič nerozhoduje), decided = createdAt->createdAt "
                    + "rozhodovacieho komentára. UTC základy, škálované na 0. WIKI4AI-238.")
    private Long waitingMs;

    /**
     * WIKI4AI-221: the same instant as {@code createdAt} but with an explicit zone —
     * ISO 8601 with a {@code Z}. It arrives **next to** the naive field, not instead of
     * it: a reader timing how long an agent has been blocked needs a zone to subtract
     * against, and D-85 keeps the naive shape every other list in this API has.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "createdAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

    /** The {@code decidedAt} instant with an explicit zone — the guard's twin (WIKI4AI-221). */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getDecidedAtUtc() {
        return Times.utc(this.decidedAt);
    }
}
