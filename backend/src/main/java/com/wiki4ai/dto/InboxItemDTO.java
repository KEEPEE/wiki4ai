package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Map;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Data Transfer Object for one entry of an actor's inbox (WIKI4AI-152).
 * Response element of {@code GET /api/v1/actors/{id}/inbox}.
 * <p>
 * Manual conversion — this project does not use MapStruct (SPEC rule 13).
 *
 * <h2>One shape for four different kinds of thing</h2>
 * The inbox merges four streams into one list, and the four streams are rows of three
 * different tables. This DTO is deliberately the union of what those rows have in common
 * rather than four DTOs with a type discriminator, because the client of an inbox reads
 * one list: {@code stream} says which stream an entry came from, {@code kind} says what
 * the row is inside that stream, and the rest is the content.
 *
 * <h2>{@code id} is stream-local, and that is not a bug</h2>
 * {@code id} is the primary key of the row in <b>its own table</b>: a {@code work_items}
 * id for {@code item}, a {@code work_item_comments} id for {@code comment} and
 * {@code mention}, a {@code work_item_events} id for {@code released}. Those are three
 * independent sequences. {@code work_items.id = 5} and {@code work_item_comments.id = 5}
 * are not the same moment and not the same row — they are unrelated facts that happen to
 * share a number. The id is therefore a key <i>within</i> its stream (it is what the
 * cursor of that stream advances over), never a key across streams. See
 * {@link ActorInboxService} for the ordering rule this implies.
 *
 * <h2>{@code createdAt} is a {@link LocalDateTime}</h2>
 * Every timestamp column of this schema is {@code TIMESTAMP} without a time zone and
 * every entity maps it to {@code LocalDateTime} (SPEC rule 11b). {@code Instant} would
 * map to {@code TIMESTAMP WITH TIME ZONE}, the postgres profile runs with
 * {@code ddl-auto: validate}, and the backend on dev .219 would not start.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Jedna polozka inboxu aktora (WIKI4AI-152)")
public class InboxItemDTO {

    /** Stream: a work item currently assigned to this actor. */
    public static final String STREAM_ITEM = "item";

    /** Stream: a comment on a work item this actor created or holds. */
    public static final String STREAM_COMMENT = "comment";

    /** Stream: a {@code handoff} comment addressed to this actor. */
    public static final String STREAM_MENTION = "mention";

    /** Stream: a claim this actor held was taken back from it. */
    public static final String STREAM_RELEASED = "released";

    /**
     * Stream: an event about a mirrored change of a work item this actor works on
     * (WIKI4AI-230). It is a stream of its own with a cursor position of its own, and not
     * an extension of {@code mention}: the mention stream is a loss-filter that only ever
     * shows a handoff addressed to this actor, so reusing it for change events would make
     * an event that names nobody unrepresentable.
     */
    public static final String STREAM_EVENTS = "events";

    /**
     * Stream: an open question of a project whose escalation policy names this actor, and
     * whose deadline has already passed (WIKI4AI-246); since WIKI4AI-238 also an
     * <b>undecided {@code approval_request}</b> of such a project — a host-change request
     * has no deadline to wait for, the agent is blocked the moment it asks, so the request
     * reaches the escalation actor immediately and leaves the stream the moment a decision
     * door has spoken. {@code kind} tells the two apart; each is answered through its own
     * existing door.
     * <p>
     * It is a stream of its own rather than an entry of {@code comment} because the
     * comment stream is scoped to items the actor created or holds, and an escalated
     * question is precisely the one sitting on an item the actor does <b>not</b> hold —
     * that is why it was escalated. Reusing {@code comment} would have meant widening that
     * stream's scope, which is a change to what existing readers get.
     * <p>
     * {@code id} is the id of the comment, so the stream pages over comments like
     * {@code comment} and {@code mention} do, and its cursor position is its own.
     */
    public static final String STREAM_ESCALATION = "escalation";

    /**
     * Stream: the actor's own availability window is closing inside
     * {@code wiki4ai.availability.window-closing-minutes} (WIKI4AI-251 MR2).
     * <p>
     * It is the only stream with <b>no table</b>: the entry is computed at read time from
     * {@code actor_availability} + {@code actor_overrides} by the same arithmetic that
     * refuses a claim with 409 {@code WINDOW_CLOSING} in that same window. Warning and
     * refusal are one comparison, so they cannot disagree about when the door closes.
     * <p>
     * {@code id} is the <b>epoch second of the closing instant</b>, not a row id. It is
     * monotonic and it is the fact itself, which is what makes the stream self-
     * deduplicating: a window that stays inside the threshold for a quarter of an hour is
     * announced once, because every later read computes the same id and the cursor has
     * already passed it. It is still stream-local — it names no row of any table, and it
     * is not comparable with an id of another stream.
     * <p>
     * {@code createdAt} is that same instant, so {@code id} and {@code createdAt} agree
     * and a reader can deduplicate on the boundary rather than on when it happened to
     * look.
     */
    public static final String STREAM_WINDOW_CLOSING = "window_closing";

    /**
     * Stream: an agent read of a vault entry flagged {@code sensitive} (V51), granted by
     * scope and naming a single entry — WIKI4AI-151.
     * <p>
     * It is derived directly from the {@code vault_read_audit} log (V50): the log already
     * answers "who read which entry, and when", and an inbox item is the same fact read by
     * the people who need to act on it. No new table, no new write path — a second copy of
     * the fact could disagree with the log it was copied from, and the log is the evidence
     * the incident of 2026-11-24 was fought over.
     * <p>
     * The reader sees the reads of <b>other</b> agents of the same vault owner: the audit
     * row's {@code user_id} is the owner of the vault read, and rows whose {@code actor_id}
     * is the reader itself are its own reads — it made them, it does not need to be told.
     * A row with no {@code actor_id} (an unbound token, an archived actor) is not the
     * reader's own read either, and it is exactly the kind of read the incident asked about,
     * so it is shown with no subject handle.
     * <p>
     * {@code id} is the id of the {@code vault_read_audit} row — a fourth independent id
     * sequence. It is <b>not</b> comparable with a {@code work_item_events} id, which is why
     * the seen-marker of WIKI4AI-153 (an event id) never advances this stream: only the
     * cursor does.
     * <p>
     * Repeated reads of the same {@code (actor, entry)} pair inside one page collapse into
     * ONE item — the window is the cursor, and a read that arrives after the cursor passed
     * is a new episode, announced again. That is the self-deduplication of
     * {@code window_closing} with a row id instead of an epoch second.
     * <p>
     * The item carries no secret material: not the entry's title, not its content — only
     * the entry's id, the reader's handle, the operation and the flag.
     */
    public static final String STREAM_VAULT = "vault";

    /**
     * Stream: a {@code decision} comment that closed <b>my</b> question — a decision whose
     * payload carries {@code answers_question_id} naming a question comment whose author is
     * this actor (WIKI4AI-269).
     * <p>
     * The incident: an agent asks a question on a card it does not own, the answer arrives
     * as a decision with {@code answers_question_id}, and the author learns of it only if
     * the decision text happens to {@code @mention} it. The comment stream is scoped to
     * items the actor created or holds, and the question was escalated precisely because it
     * sat on a foreign card — so the closure of a question is a fact the author is owed
     * regardless of who owns the card. Three managers stood 20+ minutes on 2026-11-24
     * waiting for answers that had already been written.
     * <p>
     * The stream is <b>derived</b>: no new table, no new write path, no migration. It is
     * {@code work_item_comments} read through the link WIKI4AI-263 already validates at
     * write time ({@code kind='decision'} with a resolved {@code answers_question_id} onto a
     * question of the same work item). A copied fact could disagree with the comment it was
     * copied from; the comment is the evidence.
     * <p>
     * {@code id} is the id of the <b>decision</b> comment — the same id-space as
     * {@code comment}, {@code mention} and {@code escalation}, but the stream keeps a
     * cursor position of its own ({@code question_answered:<commentId>}), exactly as
     * {@code escalation} does: sharing one position across streams that scan different row
     * sets would let reading the comment stream hide the answer (and the reverse). The
     * seen-marker of WIKI4AI-153 is an event id and never advances this position — only the
     * cursor does, the same rule as {@code vault}.
     * <p>
     * Deduplication: the item is suppressed when the same decision comment is already
     * delivered to this reader by another stream — the {@code comment} stream (the reader
     * created or holds the item the decision is written on) or the {@code mention} stream
     * (the decision text {@code @mention}ed the reader, so a mention row exists). The
     * mention/comment item carries the full comment; this stream is the supplement for the
     * reader who would otherwise receive nothing.
     * <p>
     * Hygiene: a retracted decision hides the item (the answer was withdrawn), a retracted
     * question hides it too (the question was withdrawn, the answer is moot), and the
     * expiry/supersede rules of WIKI4AI-245 apply to the decision row like every other row
     * of this table.
     */
    public static final String STREAM_QUESTION_ANSWERED = "question_answered";

    /**
     * The stream vocabulary as one text, <b>built from the constants above</b> — never
     * hand-copied.
     *
     * <h2>The failure this prevents</h2>
     * WIKI4AI-251 MR2 added a seventh stream. The list in the {@code @Schema} below was
     * updated by hand and stayed correct, but the MCP tool documentation was not and still
     * promised <i>six</i> streams. Both directions of that drift hurt: a client that trusts
     * a text naming a stream which does not exist asks for it and gets nothing, and an
     * agent that trusts a text which forgot {@code window_closing} never reads that stream —
     * so it never learns that the machine it is working on is about to go dark mid-task.
     * The vocabulary grew three times (WIKI4AI-230 {@code events}, WIKI4AI-246
     * {@code escalation}, WIKI4AI-251 {@code window_closing}) and nothing compared the texts.
     *
     * <p>This is the same cure as {@code WorkItemCommentContract#KIND_LIST_DESCRIPTION}:
     * the text is generated from the constants, and
     * {@code InboxStreamTextGuardTest} compares <b>sets</b> in both directions, so
     * rewording a description cannot break the guard while forgetting a stream always does.
     */
    public static final String STREAM_LIST_DESCRIPTION =
            STREAM_ITEM + " | " + STREAM_COMMENT + " | " + STREAM_MENTION + " | " + STREAM_RELEASED
                    + " | " + STREAM_EVENTS + " | " + STREAM_ESCALATION + " | " + STREAM_WINDOW_CLOSING
                    + " | " + STREAM_VAULT + " | " + STREAM_QUESTION_ANSWERED;

    @Schema(description = STREAM_LIST_DESCRIPTION, example = "comment")
    private String stream;

    @Schema(description = "id riadku v tabulke daneho prudu (work_items / work_item_comments"
            + " / work_item_events). NIE je to id zdielene napriec prudmi.", example = "42")
    private Long id;

    @Schema(description = "Work item, ktoreho sa polozka tyka")
    private Long workItemId;

    @Schema(description = "Vyznam 'kind' podla prudu: status ulohy (item), kind komentara"
            + " (comment, mention), nazov eventu (released)")
    private String kind;

    @Schema(description = "Titulok work itemu, ktoreho sa polozka tyka")
    private String title;

    @Schema(description = "Text polozky: telo komentara, telo work itemu; null pri 'released'")
    private String body;

    @Schema(description = "Structured payload of the comment or of the event, as JSON object."
            + " For 'mention' this is where 'to_handle' lives (WIKI4AI-149).")
    private Map<String, Object> payload;

    @Schema(description = "Kedy to vzniklo. TIMESTAMP bez casovej zony (SPEC rule 11b)")
    private LocalDateTime createdAt;

    /**
     * WIKI4AI-221: ten istý okamih ako {@code createdAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "createdAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

}
