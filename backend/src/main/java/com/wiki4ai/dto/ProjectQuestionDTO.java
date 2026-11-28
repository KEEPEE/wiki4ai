package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

/**
 * One question a project is sitting on (WIKI4AI-246).
 *
 * <p>The shape exists because of the acceptance criterion: the director has to see every
 * open question in one call. A raw comment would make each reader decode the payload and
 * work out for itself whether the question is still open, which is exactly the reading
 * the kind was introduced to remove.
 *
 * <p>{@code answered} and {@code answeredByCommentId} are derived, never stored on the
 * question: an answer is a separate decision comment pointing here, so the question is
 * never rewritten.
 */
@Data
@Builder
public class ProjectQuestionDTO {

    private Long id;
    private Long workItemId;
    private String body;

    /** From the payload. A blocking question is the one that stops the work. */
    private boolean blocking;

    /** The deadline exactly as it was written; the shape the author chose is their business. */
    private String deadline;

    private String defaultIfNoAnswer;

    /**
     * Whether the deadline has already passed at the moment the list was built
     * (WIKI4AI-246). The acceptance of the card is that an agent never waits forever:
     * after the deadline the fallback in {@code defaultIfNoAnswer} is what to do, and an
     * agent should not have to parse three date shapes and compare them with its own
     * clock to find that out.
     *
     * <p>False when the deadline is missing or unreadable — a question whose deadline
     * cannot be read cannot expire, and claiming otherwise would let an agent act on a
     * fallback nobody agreed to. It says nothing about whether the question was answered;
     * {@code answered} does that.
     */
    private boolean deadlinePassed;
    private List<?> options;
    private String recommended;

    private boolean answered;

    /** The decision that answered it, when one exists. */
    private Long answeredByCommentId;

    private LocalDateTime createdAt;

    /**
     * WIKI4AI-238, the wait-time metric. How long this question has been waiting for an
     * answer, in whole milliseconds. The definition, exactly:
     * <ul>
     *   <li><b>still waiting</b> ({@code answered=false}): from {@code createdAt} of the
     *   question comment to the instant the list was read — the row <em>still waits</em>
     *   and the number grows with every read. An elapsed deadline changes only who is
     *   told and which fallback applies, never whether the question was answered (the
     *   decision of MR !129), so a past-deadline question is still open and still
     *   counted;</li>
     *   <li><b>answered</b> ({@code answered=true}): from {@code createdAt} of the
     *   question comment to {@code createdAt} of the decision comment that answered it —
     *   the wait that actually cost the agent, frozen at the moment of the answer.</li>
     * </ul>
     * Both endpoints are UTC instants (the DB holds naive UTC, see {@link Times}); their
     * difference is a duration and carries no zone. Clamped at 0: an answer stamped
     * before its question is clock skew, not a negative wait. Summing this field over
     * the rows is the card's aggregate — how many hours of agent work the waiting cost.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Čas čakania na odpoveď v ms: open = createdAt->okamih čítania (stále čaká; "
                    + "uplynutý deadline nič nerozhoduje), answered = createdAt->createdAt odpovedného "
                    + "rozhodnutia. UTC základy, škálované na 0. WIKI4AI-238.")
    private Long waitingMs;

    /**
     * WIKI4AI-221: the same instant as {@code createdAt} but with an explicit zone —
     * ISO 8601 with a {@code Z}. It arrives **next to** the naive field, not instead of
     * it: this list is read by agents deciding what to do when a deadline passes, and a
     * deadline without a zone is a deadline nobody can compare with a clock.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "createdAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }
}
