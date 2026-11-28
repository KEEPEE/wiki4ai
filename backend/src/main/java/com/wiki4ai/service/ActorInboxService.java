package com.wiki4ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.InboxItemDTO;
import com.wiki4ai.dto.InboxResponseDTO;
import com.wiki4ai.dto.UnseenEventsDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.ProjectEscalationPolicy;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.model.WorkItemCommentMention;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.model.VaultReadAudit;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.util.Times;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectEscalationPolicyRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.VaultReadAuditRepository;
import com.wiki4ai.repository.WorkItemCommentMentionRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.util.Deadlines;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The inbox of an actor (WIKI4AI-152) and its "what is new" marker (WIKI4AI-153).
 *
 * <h2>The four streams, and what each one is</h2>
 * <table border="1">
 *   <caption>GET /api/v1/actors/{id}/inbox</caption>
 *   <tr><th>stream</th><th>rows</th><th>rule</th></tr>
 *   <tr><td>{@code item}</td><td>{@code work_items}</td>
 *       <td>{@code assignee_actor_id = :id}</td></tr>
 *   <tr><td>{@code comment}</td><td>{@code work_item_comments}</td>
 *       <td>comments of items I created or hold</td></tr>
 *   <tr><td>{@code mention}</td><td>{@code work_item_comments}</td>
 *       <td>{@code kind = 'handoff'} whose payload {@code to_handle} is my handle</td></tr>
 *   <tr><td>{@code released}</td><td>{@code work_item_events}</td>
 *       <td>events naming me as the actor whose claim was taken back</td></tr>
 * </table>
 *
 * <h2>Why the streams are NOT merged by id — the core decision of WIKI4AI-152</h2>
 * The AC says "usporiadane podla monotonneho id". Inside one stream that is exactly what
 * this class does, and it is the right ordering there: the ids of a table are its insertion
 * order, so a stream ordered by id is ordered by the order things were written.
 * <p>
 * Across streams it is meaningless, and merging by id would be a bug rather than a
 * simplification. {@code work_items.id = 5} and {@code work_item_comments.id = 5} are not
 * the same moment: they are two independent sequences counting unrelated things. A comment
 * written today can have id 5 while an item created a month ago has id 500, and merging by
 * id would present them as "5 then 500" — a claim about their order that nothing in the
 * database supports. The only ordering that means something across tables of different
 * ages is the one the rows actually carry: {@code created_at}. So:
 * <ul>
 *   <li><b>inside a stream: {@code id}</b> — monotone, index-backed, and what the keyset
 *   pagination of that stream advances over;</li>
 *   <li><b>across streams: {@code created_at}, with {@code id} only as a tie-break</b> —
 *   a tie-break, not a cross-stream ordering key, and it is there because a
 *   {@code TIMESTAMP(6)} can repeat and a list whose order is not fully determined is a
 *   bug, not a detail.</li>
 * </ul>
 *
 * <h2>Why the cursor is per-stream, and why it is opaque</h2>
 * Four keyset paginations need four positions; one number cannot carry them. Advancing a
 * single global position would either skip rows of the stream that was behind or re-read
 * rows of the stream that was ahead — the classic way a merged cursor loses data. So the
 * cursor carries one position per stream.
 * <p>
 * It is opaque because the client has no business assembling it. The encoding is
 * {@code Base64URL} over the plain text
 * {@code item:<id>,comment:<id>,mention:<id>,released:<id>}: four numbers in a fixed
 * order, nothing else. It is not Java serialization (no class name, no serialVersionUID, no
 * {@code ObjectInputStream} — a serialized object in a query parameter is an
 * deserialisation surface and a format that cannot survive a refactor of the class), it is
 * not SQL (a cursor that is a SQL fragment is an injection surface), and it is not a
 * timestamp (a timestamp cursor cannot be a keyset position). A client that treats it as a
 * string to return works; a client that decodes it is coupling itself to a format this
 * class is free to change, which is why the format is documented here and nowhere in the
 * contract.
 * <p>
 * A cursor that does not decode, does not match the shape, or is absurdly long is a
 * {@link BadRequestException} — 400, not 500. A malformed cursor is a bad request.
 *
 * <h2>Mentions are not a feature; they are handoffs</h2>
 * There is no mention table, no mention column, no {@code @name} syntax in this repository,
 * and this class does not add one. A mention is what WIKI4AI-148/149 already store: a
 * comment of {@code kind = 'handoff'} whose payload carries {@code to_handle}
 * ({@code WorkItemCommentContract.HANDOFF_TARGET_FIELD}), validated at write time to name a
 * real active actor. Reading one back is therefore: select the {@code handoff} comments of
 * the items in scope through the {@code (work_item_id, kind)} index of V22, decode each
 * payload JSON, and compare the whole value of {@code to_handle} with the actor's normalized
 * handle — the same method WIKI4AI-151 used for {@code needs_human}. No {@code LIKE} on the
 * payload TEXT, no new column, no new table, no new syntax.
 *
 * <h2>Which handoffs are in scope, and why</h2>
 * A handoff addressed to me is only worth showing if I am allowed to read the item it is
 * written on. {@code WorkItemService.requireCommentAccess} answers that for one item: a
 * foreign public project is 403, a foreign private one 404. The inbox cannot quietly show
 * what the item's own endpoint refuses, so the candidate set is the items of the projects
 * this actor is a member of ({@code project_actors}), minus the items I created or hold —
 * those are already in the {@code comment} stream, and a handoff on my own item must appear
 * once, not twice.
 * <p>
 * The consequence is stated rather than hidden: a handoff addressed to an actor that has no
 * role in the item's project is not surfaced. That is also the case where the handoff cannot
 * be acted on — acting on an item needs at least {@code worker} there — so the inbox does
 * not hide work that was reachable. Making such a handoff reachable would need a per-actor
 * index over the payload, which means a generated column or a table: a schema decision this
 * story does not own, and V24 is fixed by SPEC to exactly three indexes.
 *
 * <h2>Which events mean "an item slipped away from me"</h2>
 * {@code lease_expired} — the reaper's release of a lease whose TTL passed — and
 * {@code stale_claim_cleared} — the heal sweep's removal of a claim that was sitting on a
 * claim-free state. Those are the two events of WIKI4AI-145 that are produced by a timer and
 * therefore carry the id of the actor the change happened <i>to</i> (see
 * {@code WorkItemEventService}'s event vocabulary). {@code claim_released} is deliberately
 * NOT in the list: its {@code actor_id} is the actor that performed the transition, not the
 * one that lost the item, so filtering it by {@code actor_id = me} would report items I
 * handed over as items I lost. No new event type is invented: both names are constants of
 * {@link WorkItemEvent}.
 *
 * <h2>Constant number of statements, whatever the number of items</h2>
 * Every stream is one repository method. The item-id sets that scope the two comment
 * streams are resolved once per read, never per item, and the titles of the items referenced
 * by the comment, mention and released streams are loaded in one {@code findAllById}. A read
 * of an inbox with one item and a read of an inbox with a hundred items execute the same
 * number of statements — asserted with Hibernate's own statement counter in
 * {@code ActorInboxIntegrationTest}.
 *
 * <h2>The marker of WIKI4AI-153</h2>
 * {@code actors.last_seen_event_id} (V23), nullable, no default. An event is unseen when its
 * id is greater than the marker, and a null marker means "never read", which makes the
 * actor's whole event stream unseen. The marker is advanced only by
 * {@link #markSeen} — a GET that wrote would make the counter useless and would make a
 * retried poll silently acknowledge things. The server, not the client, decides the value:
 * an {@code eventId} in the request is clamped to the highest event id that actually exists
 * in this actor's stream, so no caller can mark events as seen before they exist. See
 * {@link #markSeen}.
 *
 * <h2>Retracted comments are out of the streams (WIKI4AI-217)</h2>
 * A comment its author (or an ADMIN) retracted stays in the audit and in the item's
 * comment list — flagged {@code retracted: true} there — but it is dropped from the
 * {@code comment} and {@code mention} streams: the card's incident was precisely
 * that agents keep reading a comment that was written by mistake. The drop is a
 * filter over rows already fetched and the per-stream cursor still advances over
 * every row scanned, so a retraction can neither rewind a cursor nor make it skip
 * other events; the response shape is untouched (D-85). The retraction comment
 * itself remains in the stream — it is the audit of the act.
 *
 * <h2>WIKI4AI-245: what a long pause leaves behind</h2>
 * The incident this card names is not a missing message; it is a reader that cannot find
 * the live one. Three optional payload keys — {@code expires_at}, {@code supersedes},
 * {@code resets_queue}, all typed in {@link WorkItemCommentContract} and all carried by
 * the payload JSON TEXT of V22, so this story adds no column and no migration — say which
 * rows still mean anything: a row whose {@code expires_at} has passed is not returned; a
 * row named by another row's {@code supersedes} array <b>or</b> by its older single-target
 * form {@code supersedes_comment_id} (WIKI4AI-243 — one key per concept is the wish; two
 * exist because 243 is public API and 245 needed an array, so the read accepts both) is not
 * returned; and a row older
 * than a {@code resets_queue} directive <b>of the same author</b> is not returned. "Same
 * author" is the whole rule: a director's reset silences the director's own earlier
 * instructions and reaches across another author's messages no further than any reader
 * would allow it to.
 * <p>
 * The decision is made over rows already fetched, exactly as WIKI4AI-217 does for a
 * retraction, and the per-stream cursor still advances over every row scanned. A hidden
 * row can therefore neither rewind a cursor nor make a page skip the rows around it, and
 * the response keeps its shape: the counts of what was hidden are additive fields that
 * appear only when something was hidden. The list is then grouped — directives first, then
 * questions, then the rest — because the acceptance criterion is "one call to reach the
 * current task", and one call that opens with the instruction is that. The grouping is a
 * property of the returned list only; the cursor is per-stream and does not know about it.
 * <p>
 * The rule is per row, not per stream. The {@code escalation} stream of WIKI4AI-246 is made
 * of rows of {@code work_item_comments} like the {@code comment} and {@code mention}
 * streams, so its rows join the one pass that answers the three questions and are hidden by
 * the same decision — a key that means something in front of a comment cannot be inert in
 * front of a question.
 *
 * <h2>WIKI4AI-151: the eighth stream, {@code vault}, is a projection of a log</h2>
 * When an agent reads a vault entry flagged {@code sensitive} and the read is granted, the
 * owner and the other agents of that owner must learn of it — not only the forensic log.
 * The log already exists: {@code vault_read_audit} (V50) writes a row for every agent vault
 * read, with the entry's flag at read time (V51). The stream is that table read through the
 * card's filter — granted, sensitive, naming a single entry, of the reader's owner's vault,
 * not the reader's own read — so there is no new table, no new write path and no migration:
 * a copied fact could disagree with the log it was copied from, and the log is the evidence.
 * Its cursor position is a {@code vault_read_audit} id, an id-space of its own: the
 * seen-marker of WIKI4AI-153 is an event id and must never advance it (see
 * {@link #resolveBefore}); only the cursor does. Repeated reads of one
 * {@code (actor, entry)} pair inside one page collapse into one item — the cursor is the
 * deduplication window, exactly as the epoch-second id makes {@code window_closing}
 * self-deduplicating.
 *
 * <h2>WIKI4AI-269: the ninth stream, {@code question_answered}, is the answer owed to the
 * author of a question</h2>
 * A {@code decision} comment whose payload carries {@code answers_question_id} closes a
 * question — WIKI4AI-263 made that closure visible to {@code project_questions} — but the
 * author of the question learned of it only when the decision text happened to
 * {@code @mention} it. The comment stream is scoped to items the reader created or holds,
 * and the incident of 2026-11-24 is precisely a question written on a card its author does
 * <b>not</b> own: three managers stood 20+ minutes waiting for answers that had already
 * been written. The closure of a question is a fact its author is owed regardless of who
 * owns the card, and this stream is that fact.
 * <p>
 * It is derived, like {@code window_closing} and {@code vault}: no new table, no new write
 * path, no migration. The rows are {@code work_item_comments} read through the link column
 * V32 added — {@code kind='decision'} with a non-null {@code answers_question_id} — and the
 * write path ({@code WorkItemCommentService.resolveAnsweredQuestion}) already validated at
 * creation time that the link names a real {@code question} comment of the same work item.
 * The read loads the named question rows and keeps the decisions whose question's
 * {@code author_actor_id} is the reader: a whole-column comparison, never a pattern on the
 * payload TEXT.
 * <p>
 * <b>The cursor position is its own</b> ({@code question_answered:<decision comment id>})
 * even though the id-space is shared with {@code comment}, {@code mention} and
 * {@code escalation} — the precedent is {@code escalation}, which pages the same table with
 * a position of its own. Sharing one position across streams that scan different row sets
 * would couple them: advancing the comment stream past a decision would hide the answer
 * from this stream, and the reverse. The seen-marker stays an event id and never advances
 * this position either — the {@code vault} rule, restated in {@link #resolveBefore}.
 * <p>
 * <b>Deduplication</b> (the card asks for it; the choice is documented): the item is
 * suppressed when the same decision comment is already delivered to this reader by another
 * stream — the {@code comment} stream (the reader created or holds the item the decision
 * sits on, the same test {@code WorkItemMentionService.alreadySeesTheComment} applies at
 * write time) or the {@code mention} stream (a mention row names the reader, so the full
 * comment already arrives there). The mention/comment item survives and this stream is the
 * supplement for the reader who would otherwise receive nothing: one fact, one item, and
 * the check does not depend on where the other stream's cursor happens to be.
 * <p>
 * <b>Hygiene</b>: the decision rows join the one pass over the touched items, so the same
 * rules hide the same rows everywhere — a retracted decision hides the item (the answer was
 * withdrawn), a retracted question hides it too (the question was withdrawn, the answer is
 * moot; the question sits on the same item as the decision, which is what the write-time
 * rule guarantees, so the same read sees its retraction), and the expiry/supersede rules of
 * WIKI4AI-245 apply to the decision row like every other row of this table.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ActorInboxService {

    /** Default page size of one stream, same shape as every other page in this API. */
    public static final int DEFAULT_LIMIT = 50;

    /** Hard ceiling of one stream's page. No query of this class can ever be larger. */
    public static final int MAX_LIMIT = 50;

    /**
     * Ceiling of the id list {@link #getUnseen} reports. The count is exact; the ids are the
     * oldest ones up to this many, so one response cannot grow without bound.
     */
    public static final int MAX_UNSEEN_EVENT_IDS = 200;

    /**
     * The nine streams, in the order their positions appear in a cursor.
     * <p>
     * WIKI4AI-251 MR2 appends {@code window_closing}. It is a <b>derived</b> stream: it
     * has no table, no row and no write path — it is computed from
     * {@code actor_availability} + {@code actor_overrides} at read time, which is the same
     * way {@code released} derives its meaning from event kinds rather than from a column.
     * A stream that was written would go stale the moment the schedule changed; this one
     * cannot, because it is the schedule.
     * <p>
     * WIKI4AI-151 appends {@code vault}. It is derived too, but from rows that already
     * exist: it is a filtered, deduplicated projection of the {@code vault_read_audit}
     * log (V50) — granted reads of sensitive entries naming a single entry, of the
     * reader's owner's vault, excluding the reader's own reads. The log was written for
     * the incident; this stream is the same fact told to the people who can act on it.
     * Its cursor position is a {@code vault_read_audit} id — a different id-space from
     * {@code work_item_events}, which is why the seen-marker of WIKI4AI-153 (an event id)
     * never advances it and only the cursor does.
     * <p>
     * WIKI4AI-269 appends {@code question_answered}. Derived the third way: from rows of
     * {@code work_item_comments} read through the answer-link column V32 added — the
     * decisions that closed a question the reader authored, wherever the question was
     * written. Its cursor position is a decision comment id, an id-space it shares with
     * {@code comment}, {@code mention} and {@code escalation}, but the position is its own
     * (the {@code escalation} precedent): one position shared by streams that scan
     * different row sets would couple their reads — advancing one stream's cursor would
     * hide rows of the others. The seen-marker never advances it either.
     */
    private static final List<String> STREAMS = List.of(
            InboxItemDTO.STREAM_ITEM, InboxItemDTO.STREAM_COMMENT,
            InboxItemDTO.STREAM_MENTION, InboxItemDTO.STREAM_RELEASED,
            InboxItemDTO.STREAM_EVENTS, InboxItemDTO.STREAM_ESCALATION,
            InboxItemDTO.STREAM_WINDOW_CLOSING, InboxItemDTO.STREAM_VAULT,
            InboxItemDTO.STREAM_QUESTION_ANSWERED);

    /**
     * The shape of a decoded cursor: non-negative positions in a fixed order.
     * <p>
     * The digit count is capped at 19 so a cursor cannot smuggle a number too large for a
     * {@code long} past the parser and out of the 400 it deserves.
     */
    // WIKI4AI-230: the fifth position is OPTIONAL in what this service accepts and always
    // present in what it emits. A deployment that adds a stream must not invalidate the
    // cursors already in the hands of its readers — an agent mid-pagination would otherwise
    // get a 400 for a cursor it did nothing wrong by holding. A missing position means 0,
    // which re-reads the stream from its start: late, never lost.
    // WIKI4AI-246: the sixth position follows the same rule, and both trailing positions
    // stay optional independently — a cursor written between the two additions (five
    // positions plus events, no escalation) is exactly as valid as one written before either.
    // WIKI4AI-251 MR2: the seventh position follows the same rule a third time. It is the
    // position of a DERIVED stream, and the rule matters more there, not less: the entry
    // recomputes itself every read, so a cursor is the only thing that stops the same
    // closing window from being announced on every poll until it closes.
    // WIKI4AI-151: the eighth position follows the rule a fourth time. A cursor written
    // before the vault stream exists is accepted with the vault position at 0, so the
    // vault stream is read from its start — the documented WIKI4AI-245 behaviour,
    // "the upgrade is late", not a bug. The position is a vault_read_audit id, and the
    // 19-digit cap keeps it inside a long exactly like every other position.
    // WIKI4AI-269: the ninth position follows the rule a fifth time. It is a decision
    // comment id — the same id-space as comment/mention/escalation — but a position of
    // its own, so an old cursor simply re-reads this stream from its start and the other
    // eight positions keep meaning exactly what they meant.
    private static final Pattern CURSOR_PATTERN = Pattern.compile(
            "^item:(0|[1-9][0-9]{0,18}),comment:(0|[1-9][0-9]{0,18}),"
                    + "mention:(0|[1-9][0-9]{0,18}),released:(0|[1-9][0-9]{0,18})"
                    + "(?:,events:(0|[1-9][0-9]{0,18}))?"
                    + "(?:,escalation:(0|[1-9][0-9]{0,18}))?"
                    + "(?:,window_closing:(0|[1-9][0-9]{0,18}))?"
                    + "(?:,vault:(0|[1-9][0-9]{0,18}))?"
                    + "(?:,question_answered:(0|[1-9][0-9]{0,18}))?$");

    /** Longest cursor this service will even try to decode. */
    private static final int MAX_CURSOR_LENGTH = 256;

    /**
     * The events that speak about this actor's lease: one that was taken away, and —
     * WIKI4AI-214 — one that is about to be.
     *
     * <p>{@code lease_expiring} joins this set rather than the change stream below because
     * it is a fact about a lease, not about a change, and because the two halves of one
     * story must not be split across two streams: an agent that reads only this stream has
     * to see the warning <i>and</i> the loss. If the warning lived elsewhere, the agent
     * that missed it would meet {@code lease_expired} with no context at all — which is
     * precisely the state of affairs WIKI4AI-214 was filed about.</p>
     *
     * <p>Adding a kind to this set is additive for readers: the stream's cursor is an event
     * id position ({@code released:<eventId>}), so every cursor already in an agent's hands
     * still means the same thing.</p>
     */
    private static final Set<String> RELEASED_EVENTS = Set.of(
            WorkItemEvent.EVENT_LEASE_EXPIRED,
            WorkItemEvent.EVENT_STALE_CLAIM_CLEARED,
            WorkItemEvent.EVENT_LEASE_EXPIRING);

    /**
     * WIKI4AI-230: the events the fifth stream is made of. Disjoint from
     * {@link #RELEASED_EVENTS} on purpose — both streams read the same append-only table,
     * and the sets must not overlap or one row would be shown twice under two cursors.
     */
    private static final Set<String> CHANGE_EVENTS = Set.of(
            WorkItemEvent.EVENT_CI_FINISHED,
            WorkItemEvent.EVENT_REVIEW_REQUESTED,
            // WIKI4AI-230 part 5b: the fact an agent has been waiting for — this
            // change may merge. It belongs to this stream and nowhere else: it is a fact about
            // a change, not about a lease, so it must not join RELEASED_EVENTS.
            WorkItemEvent.EVENT_READY_TO_MERGE,
            // WIKI4AI-220: declared touches overlap with another active item. A fact
            // about the work, not about a lease — it belongs here, and it is disjoint
            // from RELEASED_EVENTS like every other event of this stream.
            WorkItemEvent.EVENT_OVERLAP,
            // WIKI4AI-237 §4: somebody tried to retire an item this actor is holding,
            // and the attempt was refused. The only event of this stream that describes
            // a change that did not happen — which is precisely why the holder is owed
            // it: the item is still its own and nothing else would ever tell it that it
            // was targeted. Addressed at the holder, like 'overlap'.
            WorkItemEvent.EVENT_CANCEL_REQUESTED);

    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE =
            new TypeReference<>() {
            };

    private final ActorRepository actorRepository;
    private final UserRepository userRepository;
    private final WorkItemRepository workItemRepository;
    private final WorkItemCommentRepository workItemCommentRepository;

    /**
     * WIKI4AI-213: the second half of the {@code mention} stream — comments that named
     * this actor in their text, on items the actor does not own. Written by
     * {@code WorkItemMentionService} on the write path, read here by one indexed query.
     */
    private final WorkItemCommentMentionRepository workItemCommentMentionRepository;
    private final WorkItemEventRepository workItemEventRepository;
    private final ProjectActorRepository projectActorRepository;
    private final ProjectRepository projectRepository;
    private final ProjectEscalationPolicyRepository projectEscalationPolicyRepository;

    /**
     * WIKI4AI-151: the read side of the vault read audit (V50), the table the
     * {@code vault} stream is a projection of. The stream writes nothing — the log
     * already exists, written by {@code VaultReadAuditService} on every agent vault read.
     */
    private final VaultReadAuditRepository vaultReadAuditRepository;
    private final RequestActorResolver requestActorResolver;
    /**
     * WIKI4AI-141: the ADMIN half of {@link #requireInboxAccess} — see there.
     */
    private final EffectiveAdmin effectiveAdmin;
    private final ObjectMapper objectMapper;

    /**
     * WIKI4AI-251 MR2: the arithmetic behind the {@code window_closing} stream. Injected
     * as a service rather than re-derived here because the number this stream warns about
     * and the number that turns a claim into a 409 must be the same number — an inbox
     * that warned at 10 minutes while the gate refused at 15 would be a warning that
     * arrives after the door closed. One threshold, one computation, two readers.
     */
    private final WindowClosingService windowClosingService;

    /**
     * WIKI4AI-238 (D-100): the configured default for the per-project approval
     * escalation budget N — used when the project's escalation policy sets no
     * per-project value. Same shape as {@code wiki4ai.presence.stale-minutes}:
     * configuration, never a domain constant.
     */
    @org.springframework.beans.factory.annotation.Value(
            "${wiki4ai.escalation.approval-minutes:30}")
    private int defaultApprovalEscalationMinutes;

    // ── WIKI4AI-152: the inbox ────────────────────────────────────────────────

    /**
     * One page of an actor's inbox.
     *
     * @param actorId  the actor whose inbox is read
     * @param cursor   the opaque cursor of the previous page, or null for the first page
     * @param limit    page size per stream; null means {@link #DEFAULT_LIMIT}; must be
     *                 1..{@link #MAX_LIMIT}
     * @param username the authenticated caller
     * @return the merged, chronological page and the cursor of the next one
     * @throws EntityNotFoundException  the actor does not exist (404)
     * @throws AccessDeniedException    the caller may not read this actor's inbox (403)
     * @throws BadRequestException      a malformed cursor or a limit outside 1..50 (400)
     */
    public InboxResponseDTO getInbox(Long actorId, String cursor, Integer limit, String username) {
        // Request shape before identity: a malformed request is malformed for everyone, and
        // the order is also what makes the AC-154 proof possible — a request rejected on its
        // limit never reaches the database at all, which the test measures.
        int effectiveLimit = requireLimit(limit);
        Map<String, Long> after = decodeCursor(cursor);
        Actor actor = requireInboxAccess(actorId, username);
        return assembleInbox(actor, after, effectiveLimit);
    }

    /**
     * WIKI4AI-218: the projection itself, with the identity decision already made.
     *
     * <p>Extracted without changing a line of it, so that a caller which established
     * the right to read an actor's inbox by other means — the wake scheduler, whose
     * right comes from a configuration only that actor's owner or an ADMIN could have
     * written — reuses this projection instead of copying it. A second copy of the
     * five streams is how a wake would start lying about what the inbox says.</p>
     */
    private InboxResponseDTO assembleInbox(Actor actor, Map<String, Long> after, int effectiveLimit) {

        // The two id sets are resolved once per read. They are what keeps the comment
        // streams at one query each instead of one query per item.
        List<Long> myItemIds = workItemRepository.findIdsAssignedOrCreatedBy(actor.getId());
        List<Long> mentionItemIds = mentionScopeIds(actor.getId(), myItemIds);

        List<WorkItem> assigned = workItemRepository.findByAssigneeActorIdAndIdGreaterThanOrderByIdAsc(
                actor.getId(), after.get(InboxItemDTO.STREAM_ITEM), PageRequest.of(0, effectiveLimit));

        List<WorkItemComment> comments = myItemIds.isEmpty()
                ? List.of()
                : workItemCommentRepository.findByWorkItemIdInAndIdGreaterThanOrderByIdAsc(
                        myItemIds, after.get(InboxItemDTO.STREAM_COMMENT), PageRequest.of(0, effectiveLimit));

        List<WorkItemComment> handoffs = mentionItemIds.isEmpty()
                ? List.of()
                : workItemCommentRepository.findByWorkItemIdInAndKindAndIdGreaterThanOrderByIdAsc(
                        mentionItemIds, WorkItemComment.KIND_HANDOFF,
                        after.get(InboxItemDTO.STREAM_MENTION), PageRequest.of(0, effectiveLimit));

        // WIKI4AI-213: the second half of the same stream. A comment that named this actor
        // in its text, on an item the actor neither owns nor created — the case the card
        // reports, where an author wrote '@dsh219-3082-manager' and the recipient's inbox
        // stayed empty. The rows were written on the write path by WorkItemMentionService;
        // here they cost one indexed query keyed by (actor_id, comment_id).
        //
        // The stream's key stays the COMMENT id, exactly as for the handoff half, so the
        // cursor remains one number per stream and a cursor written before this change is
        // still meaningful after it.
        List<WorkItemCommentMention> mentionRows = workItemCommentMentionRepository.findMentionsAfter(
                actor.getId(), after.get(InboxItemDTO.STREAM_MENTION), PageRequest.of(0, effectiveLimit));
        List<WorkItemComment> mentioned = commentsOfMentions(mentionRows);

        List<WorkItemEvent> released = workItemEventRepository.findByActorIdAndEventInAndIdGreaterThanOrderByIdAsc(
                actor.getId(), RELEASED_EVENTS, after.get(InboxItemDTO.STREAM_RELEASED),
                PageRequest.of(0, effectiveLimit));

        // The fifth stream is the same table and the same keyset shape, filtered by the
        // other half of the event vocabulary. It is scoped by actor, not by item: an agent
        // polls its own inbox, and the events it is owed are the events that name it.
        List<WorkItemEvent> changeEvents = workItemEventRepository
                .findByActorIdAndEventInAndIdGreaterThanOrderByIdAsc(
                        actor.getId(), CHANGE_EVENTS, after.get(InboxItemDTO.STREAM_EVENTS),
                        PageRequest.of(0, effectiveLimit));

        // WIKI4AI-246: the sixth stream. A question that stopped being the assignee's
        // problem and became the escalation actor's — asked, still unanswered, and its
        // deadline already past. The expiry rule is not re-derived here: Deadlines.parse
        // is the same rule GET /projects/{id}/questions already applies, so a question
        // cannot be expired in an inbox and unexpired in that list.
        // WIKI4AI-238 widens the same stream to undecided approval_request comments:
        // a host-change request has no deadline to wait for — the agent is blocked from
        // the moment it asks — so it reaches the escalation actor the policy names at
        // once. The question rule is untouched: 246's "never waits forever" is a deadline
        // rule, and changing it would change how every existing question behaves.
        // WIKI4AI-238 part 2 (D-100): the same undecided request also reaches the
        // project's OWNER once its escalation deadline passed — the explicit optional
        // 'deadline' of the payload, or askedAt + the project's budget N (policy column
        // of V47, configured default otherwise). The stream, its shape and its cursor
        // are unchanged; only rows are added, and only to the owner's page. A passed
        // deadline flags — it never decides, never retracts, never moves a status.
        AwaitingScope awaiting = awaitingScope(
                actor, after.get(InboxItemDTO.STREAM_ESCALATION), effectiveLimit);
        List<WorkItemComment> awaitingDecisions = awaiting.rows();
        Set<Long> answeredQuestions = answeredQuestionIds(awaitingDecisions);
        Set<Long> decidedApprovals = decidedApprovalIds(awaitingDecisions);

        // WIKI4AI-269: the ninth stream. The rows are decisions that carry an answer link —
        // the column V32 added and the write path (WorkItemCommentService
        // .resolveAnsweredQuestion) already validated: kind='decision', the link names a
        // real 'question' comment of the SAME work item. Which of those decisions answer a
        // question of THIS reader is decided here by loading the named question rows and
        // comparing their author_actor_id — a whole-column comparison, never a pattern on
        // the payload TEXT, and the repository read is a derived keyset query.
        //
        // The page is the raw scanned rows: the cursor below advances over every decision
        // read, including answers to other actors' questions — the mention and escalation
        // rule, so a reader polling regularly scans only the decisions written since its
        // last poll.
        List<WorkItemComment> answeredPage = questionAnsweredPage(
                after.get(InboxItemDTO.STREAM_QUESTION_ANSWERED), effectiveLimit);
        Map<Long, WorkItemComment> questionOfDecision = questionsAnsweredBy(answeredPage);
        List<WorkItemComment> answeredToMe = answeredPage.stream()
                .filter(decision -> questionOfDecision.containsKey(decision.getId()))
                .filter(decision -> actor.getId().equals(
                        questionOfDecision.get(decision.getId()).getAuthorActorId()))
                .toList();
        // The deduplication of the card, keyed by (comment, reader) and NOT by a cursor
        // position: whether the mention stream WOULD deliver this decision must not depend
        // on where the reader's mention cursor happens to be, or a reader whose mention
        // cursor already passed the comment would get the same decision a second time here.
        Set<Long> mentionDeliveredDecisions =
                mentionDeliveredDecisionIds(answeredToMe, actor.getId());

        // Titles of the items the other streams point at, in one query.
        Map<Long, String> titles = titlesOf(referencedItemIds(comments, handoffs, mentioned,
                released, changeEvents, awaitingDecisions, answeredToMe));

        // WIKI4AI-217: a retracted comment is withdrawn from the streams — agents
        // must not keep re-reading a statement its author or an ADMIN pulled back.
        // The exclusion is a filter over the rows ALREADY READ; the cursor below
        // still advances over every row scanned, exactly as it does for a handoff
        // addressed to somebody else. Nothing about the response shape changes
        // (D-85): same items array, same cursor shape, same limit — a
        // retracted row simply never becomes an item of the page.
        //
        // WIKI4AI-245 adds two more reasons a fetched row is not shown: it expired, or
        // something newer replaced it. All three are decided in the ONE pass WIKI4AI-217
        // already made over the comment rows, so a hidden row costs this read no extra
        // statement — which is what the N+1 proof of AC 154 measures. The rows of the
        // escalation stream of WIKI4AI-246 are rows of that same table and are therefore
        // part of the same read and subject to the same three filters: an 'expires_at'
        // that passed and a 'supersedes' naming a question are not inert in front of it.
        //
        // WIKI4AI-213 adds a fourth list of comment rows to that same pass, not a fourth
        // pass: the mention stream is made of rows of work_item_comments too, so its rows
        // join the single findByWorkItemIdIn read and are hidden by the same three rules.
        // WIKI4AI-269 adds a fifth for the same reason: the question_answered stream pages
        // that same table, and a retracted or superseded decision must be hidden here by
        // the one pass, not by a second read of the same comments.
        Hygiene hygiene = hygieneOf(comments, handoffs, mentioned, awaitingDecisions, answeredToMe);
        Instant now = Instant.now();
        Hidden hidden = new Hidden();

        List<InboxItemDTO> items = new ArrayList<>();
        assigned.forEach(item -> items.add(toItemDTO(item)));
        for (WorkItemComment comment : comments) {
            if (hygiene.retracted().contains(comment.getId())) {
                continue;
            }
            if (isHidden(comment, hygiene, now, hidden)) {
                continue;
            }
            items.add(toCommentDTO(comment, InboxItemDTO.STREAM_COMMENT, titles));
        }

        // The payload is decoded here and nowhere else, and the whole value is compared:
        // 'to_handle' is a handle, not a substring.
        String handle = normalizeHandle(actor.getHandle());
        for (WorkItemComment comment : handoffs) {
            if (hygiene.retracted().contains(comment.getId())) {
                continue;
            }
            if (!addressedTo(comment, handle)) {
                continue;
            }
            if (isHidden(comment, hygiene, now, hidden)) {
                continue;
            }
            items.add(toCommentDTO(comment, InboxItemDTO.STREAM_MENTION, titles));
        }

        // WIKI4AI-213: the @mention half of the stream. A comment may be both a handoff
        // (payload 'to_handle') and an @mention of the same actor; it is then ONE item of
        // the page, not two. The stream is a set of facts the actor is owed, and the same
        // fact arriving twice is the noise that trains an agent to skim the inbox — which
        // is how a real handoff gets missed later.
        Set<Long> mentionStreamIds = new HashSet<>();
        handoffs.forEach(comment -> mentionStreamIds.add(comment.getId()));
        mentioned.stream()
                .filter(comment -> !hygiene.retracted().contains(comment.getId()))
                .filter(comment -> !mentionStreamIds.contains(comment.getId()))
                // WIKI4AI-245: the same three hygiene rules as every other stream of this
                // table. A mention of a comment that expired or that a newer comment
                // replaced is not a fact the actor is owed — it is a row the read already
                // decided not to show, and the mention stream must not be the hole through
                // which it comes back.
                .filter(comment -> !isHidden(comment, hygiene, now, hidden))
                .forEach(comment -> items.add(toCommentDTO(comment, InboxItemDTO.STREAM_MENTION, titles)));

        released.forEach(event -> items.add(toEventDTO(event, titles, InboxItemDTO.STREAM_RELEASED)));
        changeEvents.forEach(event -> items.add(toEventDTO(event, titles, InboxItemDTO.STREAM_EVENTS)));

        // Three filters over the rows already scanned, in the order that costs least:
        // answered/decided (one set lookup), retracted (one set lookup), then the deadline,
        // which has to parse the payload. An answered question is no longer anybody's
        // escalation even though its deadline passed; a retracted one was withdrawn by its
        // author. WIKI4AI-238: an approval_request is kept while UNDECIDED and needs no
        // deadline — the door that decides it (POST .../approvals/{id}/decision) appends a
        // decision comment keyed by 'approval_request_comment_id', and that key is not
        // caller-writable, so "undecided" here is exactly "no decision door has spoken".
        //
        // WIKI4AI-245 adds the fourth: the same hidden() decision that hides an expired or
        // replaced comment hides an escalation, because an escalation row is a comment with
        // a payload — 'expires_at' and 'supersedes' do not stop working at the edge of a
        // new stream. It runs last on purpose: a row that is not an escalation at all
        // (answered, withdrawn, not yet due) was never a candidate for this page, so it is
        // not reported as hidden. The two tallies are the same ones the comment and mention
        // streams feed, so one response says how much this reader was not shown in total.
        awaitingDecisions.stream()
                .filter(row -> WorkItemCommentContract.KIND_QUESTION.equals(row.getKind())
                        ? !answeredQuestions.contains(row.getId())
                        : !decidedApprovals.contains(row.getId()))
                .filter(row -> !hygiene.retracted().contains(row.getId()))
                .filter(row -> visibleToReader(row, awaiting))
                .filter(row -> !isHidden(row, hygiene, now, hidden))
                .forEach(row -> items.add(toAwaitingDTO(row, titles)));

        // WIKI4AI-269: the ninth stream's items, from the rows fetched above. The filters,
        // in the order that costs least:
        //   1. the comment stream already carries this decision when the reader created or
        //      holds its item — the same test WorkItemMentionService applies at write time
        //      when it decides a mention of such a reader is redundant;
        //   2. the mention stream already carries it when a mention row names the reader —
        //      the decision text @mentioned the question's author, so the full comment
        //      arrives there and this stream is the supplement for readers who would
        //      otherwise receive nothing, not a second copy for readers who receive it;
        //   3. a retracted decision hides the item — the answer was withdrawn, and
        //      WIKI4AI-217's rule for comment-derived streams applies;
        //   4. a retracted QUESTION hides it too — the question was withdrawn, so the
        //      answer to it is moot. The question sits on the same item as the decision
        //      (the write-time rule of WIKI4AI-263), so the one hygiene pass already saw
        //      the retraction naming it;
        //   5. the expiry/supersede rules of WIKI4AI-245 apply to the decision row like
        //      every other row of this table — a corrected decision supersedes the one
        //      this item reported, and the reader learns of the correction the same way
        //      every other stream's reader does: the superseding row arrives in its own
        //      stream, the superseded one stops being announced here.
        answeredToMe.stream()
                .filter(decision -> !myItemIds.contains(decision.getWorkItemId()))
                .filter(decision -> !mentionDeliveredDecisions.contains(decision.getId()))
                .filter(decision -> !hygiene.retracted().contains(decision.getId()))
                .filter(decision -> !hygiene.retracted()
                        .contains(questionOfDecision.get(decision.getId()).getId()))
                .filter(decision -> !isHidden(decision, hygiene, now, hidden))
                .forEach(decision -> items.add(toQuestionAnsweredDTO(
                        decision, questionOfDecision.get(decision.getId()), titles)));

        // WIKI4AI-251 MR2: the seventh stream, and the only one with no table. It is not
        // written by anything — it is computed here, from the actor's availability and the
        // overrides in force, by the same arithmetic that turns a closing window into a 409
        // WINDOW_CLOSING at claim. That identity is the whole point: an agent that is going
        // to be refused is told before it asks, and the warning and the refusal cannot
        // disagree because they are the same comparison.
        //
        // Why derived and not written: a scheduled warning would need a scheduler, and it
        // would be wrong the moment the schedule changed — an override added after the
        // warning would leave an entry announcing a close that is no longer happening, and
        // no code would ever take it back. A derived entry cannot go stale, because it IS
        // the schedule read now. The cost is that the entry has no row to page over, which
        // is what the id rule below answers.
        //
        // The id of a derived entry is the EPOCH SECOND of the closing instant. It is
        // monotonic, it is the fact (not the moment the read happened to notice it), and it
        // makes the stream self-deduplicating: a window that stays inside the threshold for
        // fifteen minutes is announced ONCE, because every later read computes the same id
        // and the cursor has already passed it. Without that, an agent polling every minute
        // would get fifteen copies of one warning — the noise that trains an agent to skim
        // the inbox, which is how a real handoff gets missed later.
        List<InboxItemDTO> windowClosing = windowClosingItems(
                actor, after.get(InboxItemDTO.STREAM_WINDOW_CLOSING));
        items.addAll(windowClosing);

        // WIKI4AI-151: the eighth stream, and the second one with no write path of its own.
        // It is a projection of vault_read_audit (V50): the log was written for the incident
        // of 2026-11-24 ("who ever read this credential?") and the card's decision (c1595)
        // is that the owner and the owner's other agents must be TOLD, not only logged. A
        // new table would put a copy between the log and the reader, and a copy can disagree
        // with the evidence it was copied from — so the stream reads the log directly.
        //
        // The fetch is one keyset query over the table's own id, like every row-backed
        // stream; it is skipped entirely for an actor with no owner (a system actor owns no
        // vault, so it can be owed no read of one). The cursor below advances over every row
        // SCANNED, not only the deduplicated ones shown — the same rule as the mention and
        // escalation streams: a row that was read has been read, and rewinding past it would
        // announce it again.
        List<VaultReadAudit> vaultRows = vaultStreamRows(
                actor, after.get(InboxItemDTO.STREAM_VAULT), effectiveLimit);
        items.addAll(vaultItems(vaultRows));

        // WIKI4AI-245: directives first, then questions, then the rest — and inside each
        // group exactly the ordering WIKI4AI-152 established. The grouping cannot disturb
        // pagination: the cursor is per-stream and is computed from the rows scanned, not
        // from the order this list happens to be returned in. An escalated question is a
        // row of kind 'question', so it ranks with the questions here without the cursor
        // definition changing anywhere.
        items.sort(Comparator.comparingInt(ActorInboxService::priority)
                .thenComparing(InboxItemDTO::getCreatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(InboxItemDTO::getId, Comparator.nullsLast(Comparator.naturalOrder())));

        Map<String, Long> next = new LinkedHashMap<>(after);
        next.put(InboxItemDTO.STREAM_ITEM, furthest(assigned, WorkItem::getId, after.get(InboxItemDTO.STREAM_ITEM)));
        next.put(InboxItemDTO.STREAM_COMMENT, furthest(comments, WorkItemComment::getId, after.get(InboxItemDTO.STREAM_COMMENT)));
        // The mention position advances over the handoffs SCANNED, not the ones kept: a
        // handoff addressed to somebody else has still been read, and rewinding past it
        // would read it again on the next poll.
        //
        // WIKI4AI-213: the same rule over the mention rows scanned, and the two halves
        // compose into one position because both are keyed by comment id. Taking the max
        // of the two is what keeps a single cursor per stream: a page that read handoff
        // 40 and mention row for comment 57 must not offer comment 45 again on the next
        // poll, and must not skip comment 60 either.
        Long mentionCursor = furthest(handoffs, WorkItemComment::getId,
                after.get(InboxItemDTO.STREAM_MENTION));
        next.put(InboxItemDTO.STREAM_MENTION,
                furthest(mentionRows, WorkItemCommentMention::getCommentId, mentionCursor));
        next.put(InboxItemDTO.STREAM_RELEASED, furthest(released, WorkItemEvent::getId, after.get(InboxItemDTO.STREAM_RELEASED)));
        next.put(InboxItemDTO.STREAM_EVENTS, furthest(changeEvents, WorkItemEvent::getId, after.get(InboxItemDTO.STREAM_EVENTS)));
        // Same rule as the mention stream: the position advances over every row SCANNED,
        // not only the escalated ones. A question that is answered, or whose deadline has
        // not come yet, or an approval that is already decided, has still been read —
        // rewinding past it would read it again on the next poll, and an escalation that
        // is re-announced is noise that trains the actor to ignore the stream.
        next.put(InboxItemDTO.STREAM_ESCALATION, furthest(awaitingDecisions, WorkItemComment::getId, after.get(InboxItemDTO.STREAM_ESCALATION)));
        // WIKI4AI-251 MR2: the position of the derived stream. It advances over the entries
        // SHOWN, which for this stream is the same as over the one candidate it can produce:
        // an entry suppressed because its id is already behind the cursor has by definition
        // nothing to add to it. A reader that never saw a closing window keeps its position
        // and will see it on the next read — the stream is late, never lost, exactly like
        // every other stream of this cursor.
        next.put(InboxItemDTO.STREAM_WINDOW_CLOSING,
                furthest(windowClosing, InboxItemDTO::getId,
                        after.get(InboxItemDTO.STREAM_WINDOW_CLOSING)));
        // WIKI4AI-151: the position of the vault stream is a vault_read_audit id — a
        // different id-space from every other position here, which is exactly why the
        // cursor, and only the cursor, advances it (markSeen's marker is an event id and
        // resolveBefore deliberately ignores this position). The position advances over
        // every audit row SCANNED, including the rows deduplicated away: an agent that read
        // the same entry three times has been read three times, and rewinding past any of
        // those rows would announce the episode again.
        next.put(InboxItemDTO.STREAM_VAULT,
                furthest(vaultRows, VaultReadAudit::getId, after.get(InboxItemDTO.STREAM_VAULT)));
        // WIKI4AI-269: the position of the ninth stream is a DECISION comment id — the same
        // id-space as comment/mention/escalation, but a position of its own (the escalation
        // precedent): one position shared by streams that scan different row sets would
        // couple their reads, and advancing the comment stream past a decision would hide
        // the answer from this stream. It advances over every decision row SCANNED,
        // including answers to other actors' questions and rows suppressed by the
        // deduplication — a row that was read has been read. And like the vault position,
        // markSeen's event-id marker never advances it: resolveBefore ignores it.
        next.put(InboxItemDTO.STREAM_QUESTION_ANSWERED,
                furthest(answeredPage, WorkItemComment::getId,
                        after.get(InboxItemDTO.STREAM_QUESTION_ANSWERED)));

        InboxResponseDTO.InboxResponseDTOBuilder response = InboxResponseDTO.builder()
                .items(items)
                .nextCursor(encodeCursor(next))
                .limit(effectiveLimit)
                .totalElements(items.size());
        // Additive, and silent when there is nothing to report: a page that hides nothing
        // is byte-for-byte the response of WIKI4AI-152, which is what the D-85 gate and
        // WorkItemCommentRetractIntegrationTest#inboxResponseShapeIsUnchanged both check.
        if (hidden.expired > 0) {
            response.expiredCount(hidden.expired);
        }
        if (hidden.superseded > 0) {
            response.supersededCount(hidden.superseded);
        }
        return response.build();
    }

    /**
     * Read one actor's inbox as the system, for WIKI4AI-218.
     *
     * <p>The public entry point enforces "an inbox is read by the actor acting as
     * itself, or by an ADMIN". A scheduler is neither, and pretending otherwise — for
     * example running the pass as an ADMIN — would hide that a system component reads
     * on someone's behalf. This method states it: reachable only from
     * {@code WakeService}, no controller routes to it, and the authority behind it is
     * the per-actor wake configuration that only the actor's owner or an ADMIN can
     * write.</p>
     */
    public InboxResponseDTO getInboxForWake(Long actorId, String cursor, Integer limit) {
        int effectiveLimit = requireLimit(limit);
        Map<String, Long> after = decodeCursor(cursor);
        Actor actor = actorRepository.findById(actorId)
                .orElseThrow(() -> new EntityNotFoundException("Actor not found with id: " + actorId));
        return assembleInbox(actor, after, effectiveLimit);
    }

    // ── WIKI4AI-153: what is new, and marking it seen ─────────────────────────

    /**
     * How many events of this actor's stream it has not been shown, and which ones.
     *
     * @param actorId  the actor
     * @param username the authenticated caller
     * @return the count, the oldest unseen ids, the current marker and the newest id of the
     *         stream — the ceiling {@link #markSeen} clamps to
     */
    public UnseenEventsDTO getUnseen(Long actorId, String username) {
        Actor actor = requireInboxAccess(actorId, username);
        Long marker = actor.getLastSeenEventId();
        PageRequest window = PageRequest.of(0, MAX_UNSEEN_EVENT_IDS);

        // NULL is not 0: with no marker every event of this actor is unseen.
        List<WorkItemEvent> unseen = marker == null
                ? workItemEventRepository.findByActorIdAndIdGreaterThanOrderByIdAsc(actor.getId(), 0L, window)
                : workItemEventRepository.findByActorIdAndIdGreaterThanOrderByIdAsc(actor.getId(), marker, window);

        List<Long> ids = new ArrayList<>();
        unseen.forEach(event -> ids.add(event.getId()));

        return UnseenEventsDTO.builder()
                .count(ids.size())
                .eventIds(ids)
                .lastSeenEventId(marker)
                .newestEventId(newestEventIdOf(actor.getId()))
                .build();
    }

    /**
     * Advance the actor's marker.
     * <p>
     * <b>The server decides the value, not the caller.</b> {@code requestedEventId} is
     * clamped to {@link #newestEventIdOf} — the highest id that actually exists in this
     * actor's event stream. Without that clamp a caller could post {@code 999999999} once and
     * spend its whole future inbox acknowledging events it never saw: an agent could silence
     * itself permanently, which is exactly the door a marker must not leave open.
     * <p>
     * The marker also never moves backwards, and a second call with nothing new changes
     * nothing and is not an error — marking seen is an acknowledgement, not a mutation with
     * a precondition.
     *
     * @param actorId          the actor
     * @param requestedEventId what the caller believes it has seen, or null to mean
     *                         "everything there is right now"
     * @param username         the authenticated caller
     */
    @Transactional
    public void markSeen(Long actorId, Long requestedEventId, String username) {
        markSeen(actorId, requestedEventId, null, username);
    }

    /**
     * Advance the marker, with the bulk form of WIKI4AI-245.
     * <p>
     * {@code before} is how an agent acknowledges a whole pause in one call instead of
     * walking it id by id, and it accepts two shapes:
     * <ul>
     *   <li><b>an ISO 8601 timestamp</b> — the marker moves to the newest event of this
     *   actor written before that instant. Everything the actor was shown up to that
     *   moment is acknowledged; anything newer is still unseen.</li>
     *   <li><b>an inbox cursor</b>, exactly as {@code inbox_poll} returned it — the marker
     *   moves to the highest event position that poll covered, which is the larger of the
     *   cursor's two event-stream positions ({@code released} and {@code events}). Those
     *   are the only two positions of a cursor that name a row of
     *   {@code work_item_events}; every other position names a row of another table — or
     *   no row at all — and has no meaning for a marker that is an event id. That includes
     *   the {@code vault} position of WIKI4AI-151: a {@code vault_read_audit} id and an
     *   event id are two independent sequences, and treating one as the other would let a
     *   mark-seen silently acknowledge vault rows or an event id rewind a vault cursor.
     *   The {@code question_answered} position of WIKI4AI-269 is a comment id and the same
     *   rule holds: mark-seen never advances that stream, only the cursor does.</li>
     * </ul>
     * Both are subject to the same clamp as {@code eventId}: the marker never passes the
     * newest event that exists, never moves backwards, and a {@code before} that resolves
     * to nothing (no event before the instant, a cursor at its start) changes nothing and
     * is not an error. A value that is neither shape is a 400 naming 'before'.
     * <p>
     * <b>When a request carries both {@code eventId} and {@code before}, {@code eventId}
     * wins and {@code before} is ignored.</b> That is a decision, not an accident:
     * {@code eventId} is the older contract and every caller that sends it means exactly
     * what it meant in WIKI4AI-153, while {@code before} is the newer convenience. The
     * alternative — intersecting the two, or letting the later one win — would make an
     * existing caller's marker depend on a field it did not send. The precedence is stated
     * in the OpenAPI description of the endpoint so it is not a rumour.
     *
     * @param before an ISO 8601 timestamp or an inbox cursor, or null
     */
    @Transactional
    public void markSeen(Long actorId, Long requestedEventId, String before, String username) {
        Actor actor = requireInboxAccess(actorId, username);

        if (requestedEventId != null && requestedEventId < 0) {
            throw new BadRequestException("Parameter 'eventId' must not be negative");
        }

        Long ceiling = newestEventIdOf(actor.getId());
        if (ceiling == null) {
            // This actor has no events at all. There is no id to advance to, and inventing
            // one — 0 in particular — is what the nullability of V23 exists to avoid.
            return;
        }

        long target;
        if (requestedEventId != null) {
            target = Math.min(requestedEventId, ceiling);
        } else if (before != null && !before.isBlank()) {
            Long resolved = resolveBefore(actor.getId(), before);
            if (resolved == null || resolved <= 0L) {
                // Nothing lies before that instant or that cursor. The marker stays where
                // it is — setting it to 0 would invent a position the actor never reached.
                return;
            }
            target = Math.min(resolved, ceiling);
        } else {
            target = ceiling;
        }
        Long current = actor.getLastSeenEventId();
        if (current != null && current >= target) {
            return;
        }
        actor.setLastSeenEventId(target);
        actorRepository.save(actor);
    }

    /**
     * Resolve the {@code before} of WIKI4AI-245 to the event id it acknowledges.
     * <p>
     * Timestamp first, cursor second, and the order is not arbitrary: a Base64URL cursor
     * never parses as an ISO 8601 instant, while an instant is what a caller writing a
     * literal date means. Anything that is neither is a 400 naming 'before' — the cursor
     * branch re-throws the decode failure with the field the caller actually sent, because
     * "Parameter 'cursor' is not a valid inbox cursor" in a body that has no cursor
     * parameter is how a 400 stops being actionable.
     *
     * @return the event id to advance to, or null when nothing lies before it
     */
    private Long resolveBefore(Long actorId, String before) {
        String value = before.trim();

        Instant cutoff = toInstant(value);
        if (cutoff != null) {
            return workItemEventRepository
                    .findFirstByActorIdAndCreatedAtLessThanOrderByIdDesc(
                            actorId, LocalDateTime.ofInstant(cutoff, ZoneOffset.UTC))
                    .map(WorkItemEvent::getId)
                    .orElse(null);
        }

        Map<String, Long> positions;
        try {
            positions = decodeCursor(value);
        } catch (BadRequestException e) {
            String shown = value.length() > 64 ? value.substring(0, 64) + "..." : value;
            throw new BadRequestException("Field 'before' must be an ISO 8601 timestamp or an"
                    + " inbox cursor returned by inbox_poll; got '" + shown + "'");
        }
        long released = positions.getOrDefault(InboxItemDTO.STREAM_RELEASED, 0L);
        long events = positions.getOrDefault(InboxItemDTO.STREAM_EVENTS, 0L);
        // WIKI4AI-151, and deliberately so: the vault position is NOT considered here.
        // The marker is an id of work_item_events and the vault position is an id of
        // vault_read_audit — two independent sequences counting unrelated things. Feeding
        // one into the other would acknowledge events that were never seen (a vault id
        // above the newest event) or clamp a real acknowledgement, and the card's test
        // pins the consequence: mark_seen(event_id = a vault row id) must leave the vault
        // item in the inbox. Only the cursor moves the vault position.
        // WIKI4AI-269 restates the rule for the ninth position: a question_answered
        // position is a work_item_comments id, and a comment id and an event id are two
        // more independent sequences — feeding one into the marker would let a decision
        // comment id silence unseen events or acknowledge nothing. The comment, mention,
        // escalation and window_closing positions are ignored for the same reason; only
        // the two event-id positions of a cursor mean anything to an event-id marker, and
        // mark-seen never advances the question_answered position.
        return Math.max(released, events);
    }

    // ── Access (SPEC rule 7: the rule lives here, once) ────────────────────────

    /**
     * Who may read an actor's inbox. The one place this rule is written.
     * <p>
     * The inbox is the most personal view this API has: it is a list of the work an actor
     * holds, what was said about it, what was handed to it and what it lost. The precedent
     * this follows is {@code WorkItemService.requireEventTimelineAccess} and
     * {@code requireCommentAccess}: a timeline and a comment thread are actor-attributed
     * history and get the strict answer — a foreign public project is 403, not 200 — while a
     * private one is 404. An inbox is the same kind of data seen from the actor's side, so it
     * gets the same strictness, with the actor rather than a project as the thing being
     * protected:
     * <ol>
     *   <li>an actor that does not exist → <b>404</b>. Actors carry no visibility column, so
     *   a foreign actor is never hidden (the same reasoning {@code ActorService.checkOwnership}
     *   states); 404 here means "no such actor", nothing else;</li>
     *   <li>an ADMIN user → <b>200</b> for any actor, as everywhere else in this project;</li>
     *   <li>the actor the verified credential names → <b>200</b>. For an agent that is the
     *   actor its {@code w4a_} token is bound to; for a human it is their own
     *   {@code kind='human'} actor, resolved by {@link RequestActorResolver} and nowhere
     *   else;</li>
     *   <li>a credential that names no actor at all — a legacy JWT, an unbound token →
     *   <b>403</b>. The inbox is per-actor and there is no actor to open it for. This is not
     *   a 404 and not a 200 with an empty body: the caller is authenticated, the inbox is
     *   simply not theirs to read;</li>
     *   <li>any other actor → <b>403</b>. A human who registered several agents reads each
     *   agent's inbox with that agent's token, or as an ADMIN. That is a consequence of the
     *   marker and the cursor being per-actor: a shared inbox would need a shared marker,
     *   and WIKI4AI-153 deliberately has one marker per agent.</li>
     * </ol>
     */
    public Actor requireInboxAccess(Long actorId, String username) {
        if (actorId == null) {
            throw new EntityNotFoundException("Actor not found with id: null");
        }
        Actor actor = actorRepository.findById(actorId)
                .orElseThrow(() -> new EntityNotFoundException("Actor not found with id: " + actorId));

        User user = resolveUser(username);
        // WIKI4AI-141: reading somebody else's inbox through the ADMIN branch is an
        // authorization decision — the role counts only on a credential that may carry
        // it. The own-actor branch below is untouched: an agent always reads its inbox.
        if (effectiveAdmin.mayActAsAdmin(user)) {
            return actor;
        }

        Long callerActorId = requestActorResolver.currentAttributionActorId(username);
        if (callerActorId == null) {
            throw new AccessDeniedException("An inbox belongs to an actor, and this credential"
                    + " names no actor; read it with a token bound to the actor");
        }
        if (!callerActorId.equals(actor.getId())) {
            throw new AccessDeniedException("You can only read the inbox of the actor you are"
                    + " acting as, or of any actor if you are an ADMIN user");
        }
        return actor;
    }

    // ── Cursor ────────────────────────────────────────────────────────────────

    /**
     * Decode the opaque cursor into its four stream positions.
     * <p>
     * Base64URL, no padding, over {@code item:<id>,comment:<id>,mention:<id>,released:<id>}.
     * Every failure — not Base64, not the shape, too long — is a 400 naming 'cursor'.
     */
    private Map<String, Long> decodeCursor(String cursor) {
        Map<String, Long> positions = new LinkedHashMap<>();
        STREAMS.forEach(stream -> positions.put(stream, 0L));
        if (cursor == null || cursor.isBlank()) {
            return positions;
        }
        if (cursor.length() > MAX_CURSOR_LENGTH) {
            throw new BadRequestException("Parameter 'cursor' is too long");
        }

        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Parameter 'cursor' is not a valid inbox cursor");
        }

        Matcher matcher = CURSOR_PATTERN.matcher(decoded);
        if (!matcher.matches()) {
            throw new BadRequestException("Parameter 'cursor' is not a valid inbox cursor");
        }
        List<String> names = List.of(InboxItemDTO.STREAM_ITEM, InboxItemDTO.STREAM_COMMENT,
                InboxItemDTO.STREAM_MENTION, InboxItemDTO.STREAM_RELEASED,
                InboxItemDTO.STREAM_EVENTS, InboxItemDTO.STREAM_ESCALATION,
                InboxItemDTO.STREAM_WINDOW_CLOSING, InboxItemDTO.STREAM_VAULT,
                InboxItemDTO.STREAM_QUESTION_ANSWERED);
        for (int i = 0; i < names.size(); i++) {
            String captured = matcher.group(i + 1);
            // null only happens for the optional trailing positions: a cursor written
            // before the stream it does not name existed.
            positions.put(names.get(i), captured == null ? 0L : Long.parseLong(captured));
        }
        return positions;
    }

    /** Encode the four positions back into the opaque cursor the client returns. */
    private String encodeCursor(Map<String, Long> positions) {
        StringBuilder raw = new StringBuilder();
        for (String stream : STREAMS) {
            if (!raw.isEmpty()) {
                raw.append(',');
            }
            raw.append(stream).append(':').append(positions.getOrDefault(stream, 0L));
        }
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(raw.toString().getBytes(StandardCharsets.UTF_8));
    }

    // ── limit ─────────────────────────────────────────────────────────────────

    /**
     * Validate the page size. AC of WIKI4AI-152: default 50, ceiling 50, and anything
     * outside 1..50 is a 400 that names 'limit' — 0, -1 and 51 included.
     * <p>
     * The ceiling is then applied a second time as {@link Math#min} when the page is built,
     * so the value {@link #MAX_LIMIT} is the largest page any query of this class can ask
     * for even if a caller is added later that does not go through this method. A request
     * asking for 10000 therefore never reaches a query as 10000 in either path.
     */
    private int requireLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_LIMIT;
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BadRequestException("Parameter 'limit' must be between 1 and " + MAX_LIMIT
                    + "; got " + limit);
        }
        return Math.min(limit, MAX_LIMIT);
    }

    // ── Scope helpers ─────────────────────────────────────────────────────────

    /**
     * Items whose handoffs may be shown to this actor: the items of the projects this actor
     * is a member of, minus the items it created or holds — those are already in the
     * {@code comment} stream. See the class comment for why membership is the scope.
     */
    private List<Long> mentionScopeIds(Long actorId, List<Long> myItemIds) {
        List<Long> projectIds = new ArrayList<>();
        projectActorRepository.findByActorId(actorId)
                .forEach(assignment -> projectIds.add(assignment.getProjectId()));
        if (projectIds.isEmpty()) {
            return List.of();
        }
        Set<Long> mine = new LinkedHashSet<>(myItemIds);
        List<Long> scoped = new ArrayList<>();
        for (Long itemId : workItemRepository.findIdsOfProjects(projectIds)) {
            if (!mine.contains(itemId)) {
                scoped.add(itemId);
            }
        }
        return scoped;
    }

    /** The highest event id of this actor's stream, or null when it has no events. */
    private Long newestEventIdOf(Long actorId) {
        return workItemEventRepository.findFirstByActorIdOrderByIdDesc(actorId)
                .map(WorkItemEvent::getId)
                .orElse(null);
    }

    private Set<Long> referencedItemIds(List<WorkItemComment> comments,
                                        List<WorkItemComment> handoffs,
                                        List<WorkItemComment> mentioned,
                                        List<WorkItemEvent> released,
                                        List<WorkItemEvent> changeEvents,
                                        List<WorkItemComment> questions,
                                        List<WorkItemComment> answeredToMe) {
        Set<Long> ids = new LinkedHashSet<>();
        comments.forEach(comment -> ids.add(comment.getWorkItemId()));
        handoffs.forEach(comment -> ids.add(comment.getWorkItemId()));
        mentioned.forEach(comment -> ids.add(comment.getWorkItemId()));
        released.forEach(event -> ids.add(event.getWorkItemId()));
        changeEvents.forEach(event -> ids.add(event.getWorkItemId()));
        questions.forEach(comment -> ids.add(comment.getWorkItemId()));
        answeredToMe.forEach(comment -> ids.add(comment.getWorkItemId()));
        return ids;
    }

    /**
     * The comments behind a page of mention rows (WIKI4AI-213), in one read and in the
     * stream's own order.
     *
     * <p>The rows arrive ordered by comment id, which is the key of this stream, and the
     * comments are re-emitted in that order rather than in whatever order
     * {@code findAllById} returns them — a page assembled out of order would sort by
     * {@code createdAt} below and could then hand the actor a comment they already read.
     * A row whose comment is gone is dropped rather than fatal: the cascade of V35 makes
     * that impossible in normal operation, and if a manual delete ever produced one, an
     * inbox read is not the place to fail an agent's poll.</p>
     */
    private List<WorkItemComment> commentsOfMentions(List<WorkItemCommentMention> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        List<Long> commentIds = rows.stream()
                .map(WorkItemCommentMention::getCommentId)
                .filter(Objects::nonNull)
                .toList();
        if (commentIds.isEmpty()) {
            return List.of();
        }
        Map<Long, WorkItemComment> byId = new LinkedHashMap<>();
        workItemCommentRepository.findAllById(commentIds)
                .forEach(comment -> byId.put(comment.getId(), comment));
        return commentIds.stream()
                .map(byId::get)
                .filter(Objects::nonNull)
                .toList();
    }

    /** One query for every title the merged page needs. Never one per row. */
    private Map<Long, String> titlesOf(Collection<Long> itemIds) {
        if (itemIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> titles = new LinkedHashMap<>();
        workItemRepository.findAllById(itemIds)
                .forEach(item -> titles.put(item.getId(), item.getTitle()));
        return titles;
    }

    /**
     * What one read of the comment rows says about the rows themselves: which are
     * retracted (WIKI4AI-217), which are superseded — by either of the two keys that
     * say so, {@code supersedes_comment_id} of WIKI4AI-243 and {@code supersedes} of
     * WIKI4AI-245 — and where an author last reset the queue.
     * <p>
     * One indexed read over the items this page's comment rows touch, then whole-key
     * matching on the decoded payload JSON — the same method {@link #addressedTo}
     * uses for {@code to_handle}, for the same reason: the payload TEXT is never
     * pattern-matched and no query of the inbox is named after it. Because the three
     * questions are asked in the one pass over the one result, WIKI4AI-245 costs this
     * read <b>zero</b> extra statements, which is what the N+1 proof of AC 154 measures.
     * <p>
     * The retraction comment itself is never in {@code retracted} — it is the audit of
     * the act, and a reader of the stream should see that a retraction happened. What
     * disappears is its target. The same holds for a directive: the directive is kept,
     * what it supersedes is the older text.
     * <p>
     * The third list is the escalation stream of WIKI4AI-246. Its rows are rows of
     * {@code work_item_comments} like the other two, so they join the one read instead of
     * getting a second one: three lists of ids, one {@code findByWorkItemIdIn}, one pass
     * over its result. A second reader over the same comments is exactly what AC 154
     * forbids, and it is what would make the statement count grow with the streams.
     * <p>
     * The fourth list (WIKI4AI-269) is the decision rows of the {@code question_answered}
     * stream — rows of the same table again, joining the same one read. Their presence in
     * the touched-item set is also what lets the retraction of a QUESTION be seen here:
     * the write-time rule of WIKI4AI-263 puts question and decision on the same work item,
     * so the one {@code findByWorkItemIdIn} over the decision's item already contains the
     * retraction comment naming the question.
     */
    private Hygiene hygieneOf(List<WorkItemComment> comments, List<WorkItemComment> handoffs,
                              List<WorkItemComment> mentioned,
                              List<WorkItemComment> questions,
                              List<WorkItemComment> answeredToMe) {
        Set<Long> itemIds = new LinkedHashSet<>();
        comments.forEach(comment -> itemIds.add(comment.getWorkItemId()));
        handoffs.forEach(comment -> itemIds.add(comment.getWorkItemId()));
        mentioned.forEach(comment -> itemIds.add(comment.getWorkItemId()));
        questions.forEach(comment -> itemIds.add(comment.getWorkItemId()));
        answeredToMe.forEach(comment -> itemIds.add(comment.getWorkItemId()));
        Set<Long> retracted = new HashSet<>();
        Set<Long> superseded = new HashSet<>();
        Map<Long, Long> newestDirectiveByAuthor = new HashMap<>();
        if (itemIds.isEmpty()) {
            return new Hygiene(retracted, superseded, newestDirectiveByAuthor);
        }
        for (WorkItemComment comment : workItemCommentRepository.findByWorkItemIdIn(itemIds)) {
            if (comment.getPayload() == null) {
                continue;
            }
            Map<String, Object> payload = decodePayload(comment.getPayload());
            if (payload == null) {
                continue;
            }
            Object raw = payload.get(WorkItemCommentService.RETRACTS_FIELD);
            if (raw instanceof Number n && n.longValue() > 0) {
                retracted.add(n.longValue());
            }
            // Two payload keys state the same relation, and the reader accepts both.
            // 'supersedes_comment_id' is the WIKI4AI-243 contract: one comment of this same
            // work item, validated at the write door by
            // WorkItemCommentService.requireSupersedeTarget and reported on the item's
            // comment list. 'supersedes' is the WIKI4AI-245 array of ids. Neither was
            // renamed and neither is public-API-deprecated, so an author who wrote the older
            // key made exactly the statement the newer key makes and is owed the same
            // hygiene: what either one names disappears here, into the same bucket.
            if (payload.get(WorkItemCommentService.SUPERSEDES_FIELD) instanceof Number n
                    && n.longValue() > 0) {
                superseded.add(n.longValue());
            }
            // 'supersedes' is an array of comment ids, validated at the write door.
            if (payload.get(WorkItemCommentContract.SUPERSEDES_LIST_FIELD) instanceof List<?> ids) {
                for (Object id : ids) {
                    if (id instanceof Number n && n.longValue() > 0) {
                        superseded.add(n.longValue());
                    }
                }
            }
            // 'resets_queue' makes this comment a directive. Only the newest one per author
            // matters: everything older than it is superseded, so the largest id of an
            // author is the line everything else is compared against. Ids of this table are
            // insertion order, which is the same fact the class comment relies on for the
            // ordering within a stream — and it is why the comparison works across items.
            if (Boolean.TRUE.equals(payload.get(WorkItemCommentContract.RESETS_QUEUE_FIELD))
                    && comment.getAuthorActorId() != null && comment.getId() != null) {
                newestDirectiveByAuthor.merge(comment.getAuthorActorId(), comment.getId(), Math::max);
            }
        }
        return new Hygiene(retracted, superseded, newestDirectiveByAuthor);
    }

    // ── WIKI4AI-246 + WIKI4AI-238: the escalation stream ──────────────────────

    /**
     * The kinds the escalation stream carries (WIKI4AI-238). A fixed list, never caller
     * input: {@code question} since WIKI4AI-246, and {@code approval_request} since this
     * card — the two comment kinds that mean "an agent is waiting on a human decision".
     */
    private static final List<String> AWAITING_KINDS = List.of(
            WorkItemCommentContract.KIND_QUESTION,
            WorkItemCommentContract.KIND_APPROVAL_REQUEST);

    /**
     * What one read of the escalation stream knows: the rows scanned, which project
     * each row's item belongs to, which of those projects name this actor as their
     * director (WIKI4AI-246/238), which of them this actor's user OWNS (the owner
     * stage of WIKI4AI-238), and each project's approval escalation budget.
     *
     * <p>A record rather than a bare list because the per-row decision below needs
     * the reader's role per project: the same undecided approval is the director's
     * problem at once and the owner's problem only after its deadline. Deriving the
     * role from the row alone would re-ask it per row — this is the one place that
     * answers it, over the indexed lookups the stream already cost.
     */
    private record AwaitingScope(List<WorkItemComment> rows,
                                 Map<Long, Long> itemToProject,
                                 Set<Long> directorProjectIds,
                                 Set<Long> ownerProjectIds,
                                 Map<Long, Integer> approvalBudgetByProject) {

        static AwaitingScope empty() {
            return new AwaitingScope(List.of(), Map.of(), Set.of(), Set.of(), Map.of());
        }
    }

    /**
     * The decision requests this actor is the escalation actor <em>for</em>, oldest id
     * first: questions whose deadline passed unanswered (WIKI4AI-246) and undecided
     * approval requests (WIKI4AI-238) — for the projects whose policy names this actor
     * as director at once, and for the projects this actor's user owns only after the
     * approval's escalation deadline (the completion of that card, D-100).
     *
     * <p>Two indexed lookups regardless of how many projects name the actor: the policies
     * that name it, then the items of those projects. The alternative — walking every
     * project and asking its policy — is one read per project on the hottest endpoint in
     * the system, and the actor with the most projects is precisely the one polling most.
     * The owner lookup runs only for a {@code kind='human'} actor: an AGENT is never a
     * project owner no matter who registered it, and letting an agent borrow its
     * registrant's ownership would turn every inbox into a broadcast.
     *
     * <p>The keyset is the comment id, the same shape the {@code comment} and
     * {@code mention} streams use, because the rows are rows of that table. Widening the
     * kind set or the reader set does not touch the cursor: one position advances over
     * every row scanned, whatever kind it carries or whatever role pulled it in.
     */
    private AwaitingScope awaitingScope(Actor actor, Long afterId, int limit) {
        List<ProjectEscalationPolicy> directorPolicies = projectEscalationPolicyRepository
                .findByDirectorActorId(actor.getId());
        Set<Long> directorProjectIds = directorPolicies.stream()
                .map(ProjectEscalationPolicy::getProjectId)
                .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
        Set<Long> ownerProjectIds = new LinkedHashSet<>(ownedProjectIds(actor));
        if (directorProjectIds.isEmpty() && ownerProjectIds.isEmpty()) {
            return AwaitingScope.empty();
        }
        Set<Long> projectIds = new LinkedHashSet<>(directorProjectIds);
        projectIds.addAll(ownerProjectIds);

        Map<Long, Long> itemToProject = new HashMap<>();
        for (WorkItem item : workItemRepository.findByProjectIdIn(projectIds)) {
            itemToProject.put(item.getId(), item.getProjectId());
        }
        if (itemToProject.isEmpty()) {
            return AwaitingScope.empty();
        }

        List<WorkItemComment> rows =
                workItemCommentRepository.findByWorkItemIdInAndKindInAndIdGreaterThanOrderByIdAsc(
                        itemToProject.keySet(), AWAITING_KINDS, afterId, PageRequest.of(0, limit));

        // The budgets: the director policies are already in hand; the owner-only
        // projects cost one findAllById. A project with no policy row simply has no
        // entry here, and the lookup below falls back to the configured default.
        Map<Long, Integer> budgets = new HashMap<>();
        directorPolicies.forEach(policy ->
                budgets.put(policy.getProjectId(), policy.getApprovalEscalationMinutes()));
        List<Long> ownerOnly = ownerProjectIds.stream()
                .filter(id -> !budgets.containsKey(id)).toList();
        if (!ownerOnly.isEmpty()) {
            projectEscalationPolicyRepository.findAllById(ownerOnly).forEach(policy ->
                    budgets.put(policy.getProjectId(), policy.getApprovalEscalationMinutes()));
        }
        return new AwaitingScope(rows, itemToProject, directorProjectIds, ownerProjectIds, budgets);
    }

    /**
     * The projects whose owner is the user behind this human actor. Agents never
     * qualify — see {@link #awaitingScope}.
     */
    private List<Long> ownedProjectIds(Actor actor) {
        if (!Actor.KIND_HUMAN.equals(actor.getKind()) || actor.getOwnerUserId() == null) {
            return List.of();
        }
        return projectRepository.findByOwnerId(actor.getOwnerUserId()).stream()
                .map(Project::getId)
                .toList();
    }

    /**
     * Whether a scanned escalation row belongs on THIS reader's page.
     *
     * <p>A question escalates to the director the policy names, after its deadline —
     * the WIKI4AI-246 rule, untouched, and an owner who is not the director sees no
     * questions: the owner stage of WIKI4AI-238 is about approval requests, and
     * quietly widening the question rule would change how every existing question
     * behaves.
     *
     * <p>An undecided approval request reaches the director at once (!88: the agent
     * is blocked from the moment it asks) and reaches the owner of the project only
     * once {@link #approvalEscalationDue} says the budget ran out. A reader who is
     * both director and owner gets the row once — rows are unique by comment id and
     * the director branch answers first.
     */
    private boolean visibleToReader(WorkItemComment row, AwaitingScope scope) {
        Long projectId = scope.itemToProject().get(row.getWorkItemId());
        if (projectId == null) {
            return false;
        }
        boolean isDirector = scope.directorProjectIds().contains(projectId);
        if (WorkItemCommentContract.KIND_QUESTION.equals(row.getKind())) {
            return isDirector && deadlinePassed(row);
        }
        if (isDirector) {
            return true;
        }
        return scope.ownerProjectIds().contains(projectId)
                && approvalEscalationDue(row, scope.approvalBudgetByProject().get(projectId));
    }

    /**
     * Whether an undecided approval request has become the owner's problem
     * (WIKI4AI-238, D-100).
     *
     * <p>The instant it bites at is the explicit optional {@code deadline} of the
     * payload when one was written — the same key, parsed by the same
     * {@link Deadlines#parse} the question rule uses, so the two readings cannot
     * disagree about what a written deadline means — and otherwise the request's
     * creation plus the project's budget N (the V47 column, falling back to the
     * configured default). An unreadable explicit deadline behaves exactly as an
     * unreadable question deadline does (WIKI4AI-246): it does not bite, because
     * escalating on a date nobody agreed to would put the owner's attention on a
     * deadline the asker never wrote.
     *
     * <p>This answers ONLY "is it due to flag". It never decides the request, never
     * writes a comment, never moves a status — the decision door stays the human one
     * of WIKI4AI-240. That is the whole D-100 ruling: an elapsed deadline changes
     * who is told, never what is true.
     */
    private boolean approvalEscalationDue(WorkItemComment request, Integer projectBudgetMinutes) {
        Map<String, Object> payload = decodePayload(request.getPayload());
        Object raw = payload == null
                ? null : payload.get(WorkItemCommentContract.QUESTION_DEADLINE_FIELD);
        Instant explicit = Deadlines.parse(raw instanceof String text ? text : null);
        if (explicit != null) {
            return Instant.now().isAfter(explicit);
        }
        if (request.getCreatedAt() == null) {
            return false;
        }
        int budget = projectBudgetMinutes != null
                ? projectBudgetMinutes : defaultApprovalEscalationMinutes;
        Instant bitesAt = request.getCreatedAt().toInstant(ZoneOffset.UTC)
                .plus(budget, java.time.temporal.ChronoUnit.MINUTES);
        return Instant.now().isAfter(bitesAt);
    }

    /**
     * Which of these questions already have an answer (a {@code decision} pointing at them).
     *
     * <p>Derived, never stored — the same rule {@code listProjectQuestions} uses, so the
     * two readings of "is it still open" cannot drift apart.
     */
    private Set<Long> answeredQuestionIds(List<WorkItemComment> rows) {
        List<Long> questionIds = rows.stream()
                .filter(row -> WorkItemCommentContract.KIND_QUESTION.equals(row.getKind()))
                .map(WorkItemComment::getId)
                .toList();
        if (questionIds.isEmpty()) {
            return Set.of();
        }
        return workItemCommentRepository.findByKindAndAnswersQuestionIdIn(
                        WorkItemCommentContract.KIND_DECISION, questionIds)
                .stream()
                .map(WorkItemComment::getAnswersQuestionId)
                .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * Which of these approval requests already have a decision (WIKI4AI-238).
     *
     * <p>The relation is the payload key {@code approval_request_comment_id} of a
     * {@code decision} comment — the same key {@code WorkItemCommentService.approvalDecisionMap}
     * reads, with the same requirement that the outcome be one of the two enumerated
     * values, so a request cannot read {@code approved} on the comment endpoint and stay
     * an escalation in an inbox. One query over the items the page touched; the payload
     * TEXT is decoded and matched whole, never pattern-matched.
     */
    private Set<Long> decidedApprovalIds(List<WorkItemComment> rows) {
        List<WorkItemComment> requests = rows.stream()
                .filter(row -> WorkItemCommentContract.KIND_APPROVAL_REQUEST.equals(row.getKind()))
                .toList();
        if (requests.isEmpty()) {
            return Set.of();
        }
        Set<Long> wanted = requests.stream().map(WorkItemComment::getId)
                .collect(java.util.stream.Collectors.toSet());
        List<Long> itemIds = requests.stream().map(WorkItemComment::getWorkItemId)
                .distinct().toList();
        Set<Long> decided = new HashSet<>();
        for (WorkItemComment decision : workItemCommentRepository
                .findByWorkItemIdInAndKindOrderByCreatedAtAscIdAsc(
                        itemIds, WorkItemCommentContract.KIND_DECISION)) {
            Map<String, Object> payload = decodePayload(decision.getPayload());
            if (payload == null) {
                continue;
            }
            Object outcome = payload.get(WorkItemCommentContract.APPROVAL_OUTCOME_FIELD);
            if (!WorkItemCommentContract.APPROVAL_OUTCOME_APPROVED.equals(outcome)
                    && !WorkItemCommentContract.APPROVAL_OUTCOME_DENIED.equals(outcome)) {
                continue;
            }
            if (payload.get(WorkItemCommentContract.APPROVAL_REQUEST_FIELD) instanceof Number n
                    && wanted.contains(n.longValue())) {
                decided.add(n.longValue());
            }
        }
        return decided;
    }

    /**
     * Whether the question's own deadline has already passed.
     *
     * <p>{@link Deadlines#parse} is the one rule for the many shapes an agent writes a
     * deadline in, and it returns null for anything it cannot read. A question with an
     * unreadable deadline therefore never escalates: escalating on a date nobody agreed to
     * would put the escalation actor's name on a deadline the asker never wrote.
     *
     * <p>Approval requests skip this rule entirely (WIKI4AI-238): a request carries no
     * deadline because the agent is blocked from the moment it asks, and inventing one
     * would gate the card's "visible within a minute" acceptance on a field the contract
     * does not have.
     */
    private boolean deadlinePassed(WorkItemComment question) {
        Map<String, Object> payload = decodePayload(question.getPayload());
        if (payload == null) {
            return false;
        }
        Object raw = payload.get(WorkItemCommentContract.QUESTION_DEADLINE_FIELD);
        java.time.Instant bitesAt = Deadlines.parse(raw instanceof String text ? text : null);
        return bitesAt != null && java.time.Instant.now().isAfter(bitesAt);
    }

    private InboxItemDTO toAwaitingDTO(WorkItemComment row, Map<Long, String> titles) {
        return InboxItemDTO.builder()
                .stream(InboxItemDTO.STREAM_ESCALATION)
                .id(row.getId())
                .workItemId(row.getWorkItemId())
                // 'kind' says what the row is inside its stream; here the row is a
                // decision-request comment, so the kind is the comment's kind —
                // 'question' or, since WIKI4AI-238, 'approval_request'. The reader tells
                // the two apart by this field and answers each through its own door.
                .kind(row.getKind())
                .title(titles.get(row.getWorkItemId()))
                .body(row.getBody())
                .payload(decodePayload(row.getPayload()))
                .createdAt(row.getCreatedAt())
                .build();
    }

    // ── WIKI4AI-245: what a page hides, and in which order it shows the rest ──

    /**
     * The three sets one pass over the comment rows of a page produces. A record rather
     * than three return values because they are one answer to one question — "which of
     * these rows still mean something to this reader".
     */
    private record Hygiene(Set<Long> retracted, Set<Long> superseded,
                           Map<Long, Long> newestDirectiveByAuthor) {
    }

    /** Mutable tally of what the page hid, so the response can say how much of each. */
    private static final class Hidden {
        private int expired;
        private int superseded;
    }

    /**
     * Whether a comment row is hidden from this page, and in which bucket it was counted.
     * <p>
     * Expiry is checked first: a row that expired has stopped meaning anything on its own,
     * while being superseded is a statement another row made about it. The order only
     * affects which counter moves, never whether the row is shown.
     */
    private boolean isHidden(WorkItemComment comment, Hygiene hygiene, Instant now, Hidden hidden) {
        Map<String, Object> payload = decodePayload(comment.getPayload());
        Instant expiresAt = payload == null ? null : toInstant(payload.get(WorkItemCommentContract.EXPIRES_AT_FIELD));
        if (expiresAt != null && expiresAt.isBefore(now)) {
            hidden.expired++;
            return true;
        }
        if (isSuperseded(comment, hygiene)) {
            hidden.superseded++;
            return true;
        }
        return false;
    }

    /**
     * Whether something newer replaced this row: an explicit naming of it by either
     * supersede key — the single {@code supersedes_comment_id} of WIKI4AI-243 or the
     * {@code supersedes} array of WIKI4AI-245 — or an author's {@code resets_queue}
     * directive that is newer than it.
     * <p>
     * The two keys are one question with one answer here. They differ in how much an
     * author can name in one comment (one target versus several) and in what the write
     * door demands of the target, not in what the reader does with a row that was named:
     * it is gone from the stream and counted in {@code supersededCount} either way.
     * <p>
     * The directive branch is the card's rule read literally — <i>same author</i>. A reset
     * is one actor withdrawing its own earlier statements; it is not a power over what
     * somebody else said, and the inbox does not lend it one.
     */
    private boolean isSuperseded(WorkItemComment comment, Hygiene hygiene) {
        if (hygiene.superseded().contains(comment.getId())) {
            return true;
        }
        Long directiveId = hygiene.newestDirectiveByAuthor().get(comment.getAuthorActorId());
        return directiveId != null && comment.getId() != null && directiveId > comment.getId();
    }

    /**
     * The {@code window_closing} entry of one actor, or an empty list.
     *
     * <p>One entry, never more: a reader is owed the next boundary of its own window, and
     * the arithmetic behind it already answers "the next one". A list is returned rather
     * than a nullable DTO so the caller appends it the way it appends every other stream
     * and the cursor is computed the same way for all seven.
     *
     * @param actorId  the actor whose window is read
     * @param after    this reader's position in the stream; an entry at or behind it has
     *                 already been announced to it and is not announced twice
     */
    private List<InboxItemDTO> windowClosingItems(Actor actor, Long after) {
        Optional<WindowClosingService.Closing> closing =
                windowClosingService.actorClosingSoon(actor.getId());
        if (closing.isEmpty()) {
            return List.of();
        }
        WindowClosingService.Closing value = closing.get();
        long id = value.at().getEpochSecond();
        if (after != null && id <= after) {
            return List.of();
        }
        String closesAt = Times.utc(ResourceScheduleCalculator.toUtcLocal(value.at()));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("subject", "actor");
        payload.put("subjectId", actor.getId());
        payload.put("handle", actor.getHandle());
        payload.put("closesAtUtc", closesAt);
        payload.put("minutesLeft", value.minutesLeft());
        payload.put("thresholdMinutes", windowClosingService.getWindowClosingMinutes());
        payload.put("consequence", "claim is refused with 409 "
                + WindowClosingService.WINDOW_CLOSING_TOKEN
                + " inside the threshold; extend the window with POST /api/v1/actors/"
                + actor.getId() + "/override");
        // createdAt is the boundary itself, not the moment of this read. The entry is about
        // one instant, its id is that instant, and having the two agree is what lets a
        // reader deduplicate on the fact rather than on when it was first noticed.
        return List.of(InboxItemDTO.builder()
                .stream(InboxItemDTO.STREAM_WINDOW_CLOSING)
                .id(id)
                .kind(InboxItemDTO.STREAM_WINDOW_CLOSING)
                .body("Window of actor '" + actor.getHandle() + "' closes at " + closesAt
                        + " — " + value.minutesLeft() + " minute(s) left, inside the "
                        + windowClosingService.getWindowClosingMinutes()
                        + " minute threshold.")
                .payload(payload)
                .createdAt(ResourceScheduleCalculator.toUtcLocal(value.at()))
                .build());
    }

    // ── WIKI4AI-151: the vault stream ─────────────────────────────────────────

    /**
     * One keyset page of the {@code vault} stream's rows (WIKI4AI-151).
     * <p>
     * The filter itself lives in the repository query and is documented there clause by
     * clause; this method adds only the one decision the query cannot make: an actor with
     * <b>no owner</b> (a system actor) owns no vault and can never be owed a read of one,
     * so the query is skipped — keeping the AC 154 promise that a read of an inbox with
     * nothing in it costs the same statements as one with something.
     * <p>
     * The page is the raw scanned rows, not the shown items: the cursor advances over what
     * was read, and the deduplication below is a decision about display, not about what the
     * log contained.
     */
    private List<VaultReadAudit> vaultStreamRows(Actor actor, Long after, int limit) {
        if (actor.getOwnerUserId() == null) {
            return List.of();
        }
        return vaultReadAuditRepository.findVaultStreamPage(
                actor.getOwnerUserId(), actor.getId(),
                after == null ? 0L : after, PageRequest.of(0, limit));
    }

    /**
     * The shown items of a page of vault rows: one item per {@code (actor, entry)} pair,
     * represented by the <b>last</b> row of that pair inside the page.
     * <p>
     * Why dedup at all: an agent that walks a credential reads it several times in one
     * sitting, and an inbox that announces every keystroke is the noise that trains a
     * reader to skim — which is how the one read that mattered gets missed. Why the last
     * row: it carries the newest {@code created_at} of the episode, and an item about a
     * read should be stamped when the read last happened, not when it first did.
     * <p>
     * Why the cursor is the window: the deduplication is per page, and the cursor advances
     * over every scanned row, so a read that arrives after the cursor passed is a
     * <b>new episode</b> and is announced again — the same self-deduplication shape as
     * {@code window_closing}, with a row id where that stream has an epoch second. An
     * agent polling every minute gets one item per (reader, entry) it has not already been
     * told about, not one per query.
     * <p>
     * Package-private static: the unit test of the card tests this collapse directly.
     */
    static List<VaultReadAudit> dedupVaultRows(List<VaultReadAudit> rows) {
        Map<String, VaultReadAudit> lastOfPair = new LinkedHashMap<>();
        for (VaultReadAudit row : rows) {
            // Rows arrive ordered by id ascending, so a later put for the same pair
            // replaces the earlier one and the map keeps the last row of each pair.
            lastOfPair.put(pairKeyOf(row), row);
        }
        // Keep exactly the rows that ARE their pair's last row: the survivors stay in
        // id order, the order the page arrived in, without a second sort.
        List<VaultReadAudit> kept = new ArrayList<>();
        for (VaultReadAudit row : rows) {
            if (lastOfPair.get(pairKeyOf(row)) == row) {
                kept.add(row);
            }
        }
        return kept;
    }

    /** The pair identity of an audit row for the deduplication: reader and entry. */
    private static String pairKeyOf(VaultReadAudit row) {
        return (row.getActorId() == null ? "-" : row.getActorId()) + ":" + row.getEntryId();
    }

    /**
     * Map the deduplicated rows to items, resolving the readers' handles in
     * <b>one</b> {@code findAllById} — the same constant-statement rule the comment,
     * mention and released streams follow for item titles.
     * <p>
     * No secret material, not even the entry's title: the item names the entry by id, the
     * reader by handle, and says what happened ("agent X read sensitive entry N"). A
     * notification that leaked what was read would defeat the audit it reports.
     */
    private List<InboxItemDTO> vaultItems(List<VaultReadAudit> rows) {
        List<VaultReadAudit> kept = dedupVaultRows(rows);
        if (kept.isEmpty()) {
            return List.of();
        }
        Set<Long> readerIds = kept.stream()
                .map(VaultReadAudit::getActorId)
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        Map<Long, String> handles = readerIds.isEmpty()
                ? Map.of()
                : actorRepository.findAllById(readerIds).stream()
                        .collect(java.util.stream.Collectors.toMap(Actor::getId, Actor::getHandle));
        return kept.stream().map(row -> toVaultDTO(row, handles)).toList();
    }

    /** One vault audit row as one inbox item. Payload keys are fixed and secret-free. */
    private InboxItemDTO toVaultDTO(VaultReadAudit row, Map<Long, String> handles) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("entryId", row.getEntryId());
        payload.put("operation", row.getOperation());
        payload.put("sensitive", true);
        String reader;
        if (row.getActorId() == null) {
            // An unbound token or an archived actor: the read is still a read, and the
            // incident asked about exactly those — it is shown with no subject handle.
            reader = "an agent token not bound to an actor";
        } else {
            payload.put("subjectActorId", row.getActorId());
            String handle = handles.get(row.getActorId());
            if (handle != null) {
                payload.put("subjectActorHandle", handle);
            }
            reader = "agent '" + (handle != null ? handle : "id " + row.getActorId()) + "'";
        }
        return InboxItemDTO.builder()
                .stream(InboxItemDTO.STREAM_VAULT)
                .id(row.getId())
                .kind(row.getOperation())
                .body(reader + " read vault entry " + row.getEntryId()
                        + " (flagged sensitive, " + row.getOperation() + " read, granted).")
                .payload(payload)
                .createdAt(row.getCreatedAt())
                .build();
    }

    // ── WIKI4AI-269: the question_answered stream ─────────────────────────────

    /**
     * The keyset page of decisions that carry an answer link (WIKI4AI-269).
     *
     * <p>One derived query — {@code kind = 'decision' AND answers_question_id IS NOT NULL
     * AND id > ? ORDER BY id} — over the link column V32 added, with
     * {@code idx_wic_answers_question} making the not-null side an index scan. No
     * {@code @Query} on this repository (the {@code NoOffset} guard), no pattern on the
     * payload TEXT: which decisions answer a question of the reader is decided afterwards
     * by whole-column comparison of the loaded question rows' {@code author_actor_id}.</p>
     */
    private List<WorkItemComment> questionAnsweredPage(Long after, int limit) {
        return workItemCommentRepository
                .findByKindAndAnswersQuestionIdIsNotNullAndIdGreaterThanOrderByIdAsc(
                        WorkItemCommentContract.KIND_DECISION, after, PageRequest.of(0, limit));
    }

    /**
     * The question each scanned decision closes, resolved in <b>one</b>
     * {@code findAllById} — the constant-statement rule every other stream follows for
     * its referenced rows (titles, mention comments, vault handles).
     *
     * <p>A decision whose question row is absent maps to nothing and its decision is
     * dropped: the stream is made of "your question was answered", and without the
     * question there is no author to owe and no question to name. Comments are immutable
     * and undeletable through the API, so in normal operation the link always resolves —
     * the write door validated it — and the drop branch exists for the manual-delete case
     * the read already tolerates elsewhere ({@link #commentsOfMentions}).</p>
     */
    private Map<Long, WorkItemComment> questionsAnsweredBy(List<WorkItemComment> decisions) {
        if (decisions.isEmpty()) {
            return Map.of();
        }
        List<Long> questionIds = decisions.stream()
                .map(WorkItemComment::getAnswersQuestionId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (questionIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, WorkItemComment> questions = new HashMap<>();
        workItemCommentRepository.findAllById(questionIds)
                .forEach(question -> questions.put(question.getId(), question));
        Map<Long, WorkItemComment> byDecision = new LinkedHashMap<>();
        for (WorkItemComment decision : decisions) {
            WorkItemComment question = decision.getAnswersQuestionId() == null
                    ? null : questions.get(decision.getAnswersQuestionId());
            if (question != null) {
                byDecision.put(decision.getId(), question);
            }
        }
        return byDecision;
    }

    /**
     * Which of the reader's answered decisions the mention stream would already deliver
     * (WIKI4AI-269). Keyed by the {@code (comment_id, actor_id)} pair of V35, not by a
     * cursor position: the deduplication must not depend on where the reader's mention
     * cursor happens to be, or a reader whose mention cursor already passed the comment
     * would receive the same decision a second time through this stream.
     */
    private Set<Long> mentionDeliveredDecisionIds(List<WorkItemComment> decisions, Long actorId) {
        if (decisions.isEmpty()) {
            return Set.of();
        }
        List<Long> commentIds = decisions.stream().map(WorkItemComment::getId).toList();
        return workItemCommentMentionRepository.findByCommentIdInAndActorId(commentIds, actorId)
                .stream()
                .map(WorkItemCommentMention::getCommentId)
                .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * One answered question as one inbox item. The <b>decision</b> is the fact, so its id,
     * its body and its payload are what the item carries — and the link the card asks for
     * is the pair the item itself is: {@code workItemId} plus {@code id}, the decision
     * comment id, restated in the payload as {@code decisionCommentId} so a reader holding
     * one item needs no second call to know which comment closed which question.
     *
     * <p>The question travels as the two keys that let the author act from the item alone:
     * {@code questionCommentId} and {@code questionBody}. The body falls back to the
     * decision's payload {@code what} when the comment has no body text, because the
     * decision contract requires WHAT was decided, and that is the short text the card
     * asks the item to carry.</p>
     */
    private InboxItemDTO toQuestionAnsweredDTO(WorkItemComment decision, WorkItemComment question,
                                               Map<Long, String> titles) {
        Map<String, Object> decoded = decodePayload(decision.getPayload());
        Map<String, Object> payload = decoded == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(decoded);
        payload.put("decisionCommentId", decision.getId());
        payload.put("questionCommentId", question.getId());
        payload.put("questionBody", question.getBody());

        String body = decision.getBody();
        if (body == null || body.isBlank()) {
            // The decision contract's required 'what' — the literal the contract validates,
            // which has no constant of its own.
            Object what = payload.get("what");
            body = what instanceof String text && !text.isBlank() ? text : null;
        }
        return InboxItemDTO.builder()
                .stream(InboxItemDTO.STREAM_QUESTION_ANSWERED)
                .id(decision.getId())
                .workItemId(decision.getWorkItemId())
                .kind(decision.getKind())
                .title(titles.get(decision.getWorkItemId()))
                .body(body)
                .payload(payload)
                .createdAt(decision.getCreatedAt())
                .build();
    }

    /**
     * The display rank of one item (WIKI4AI-245): 0 directive, 1 question, 2 everything
     * else. A directive is recognised by the key that made it one, not by a kind — any
     * kind may carry {@code resets_queue}, which is what makes "the director changed the
     * plan" expressible as a {@code note} as well as a {@code handoff}.
     */
    private static int priority(InboxItemDTO item) {
        Map<String, Object> payload = item.getPayload();
        if (payload != null && Boolean.TRUE.equals(payload.get(WorkItemCommentContract.RESETS_QUEUE_FIELD))) {
            return 0;
        }
        if (WorkItemCommentContract.KIND_QUESTION.equals(item.getKind())) {
            return 1;
        }
        return 2;
    }

    /**
     * An ISO 8601 instant as an {@link Instant}, or null when the value is not one.
     * <p>
     * The same three shapes {@code WorkItemCommentContract.isIsoDateTime} accepts, tried in
     * the same order, so the write door and the read door agree about what a timestamp is —
     * a value that passes validation is a value this can compare, and one that this cannot
     * read is a value that was never stored. Null rather than an exception on a stored row
     * keeps the rule of {@link #decodePayload}: a row written before this story exists is
     * not a bad request now, and an inbox read is not taken down by one odd value.
     */
    private Instant toInstant(Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException ignored) {
            // not an offset date-time
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException ignored) {
            // not an instant
        }
        try {
            return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // not a naive date-time
        }
        try {
            return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    // ── Conversion ────────────────────────────────────────────────────────────

    private InboxItemDTO toItemDTO(WorkItem item) {
        return InboxItemDTO.builder()
                .stream(InboxItemDTO.STREAM_ITEM)
                .id(item.getId())
                .workItemId(item.getId())
                .kind(item.getStatus())
                .title(item.getTitle())
                .body(item.getBody())
                .createdAt(item.getCreatedAt())
                .build();
    }

    private InboxItemDTO toCommentDTO(WorkItemComment comment, String stream, Map<Long, String> titles) {
        return InboxItemDTO.builder()
                .stream(stream)
                .id(comment.getId())
                .workItemId(comment.getWorkItemId())
                .kind(comment.getKind())
                .title(titles.get(comment.getWorkItemId()))
                .body(comment.getBody())
                .payload(decodePayload(comment.getPayload()))
                .createdAt(comment.getCreatedAt())
                .build();
    }

    private InboxItemDTO toEventDTO(WorkItemEvent event, Map<Long, String> titles, String stream) {
        return InboxItemDTO.builder()
                .stream(stream)
                .id(event.getId())
                .workItemId(event.getWorkItemId())
                .kind(event.getEvent())
                .title(titles.get(event.getWorkItemId()))
                .payload(decodePayload(event.getPayload()))
                .createdAt(event.getCreatedAt())
                .build();
    }

    /**
     * Payload JSON as a map, or null.
     * <p>
     * Null on unparsable stored text rather than an exception: a row written before this
     * class existed is not a bad request now, and an inbox read must not be taken down by
     * one odd row.
     */
    private Map<String, Object> decodePayload(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(payload, PAYLOAD_TYPE);
        } catch (Exception e) {
            log.warn("Inbox: payload of a work item row is not a JSON object and is reported"
                    + " without it: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Whether a {@code handoff} comment is addressed to this handle.
     * <p>
     * Whole-value comparison of the decoded {@code to_handle} against the actor's normalized
     * handle — the same normalization {@code ActorService} and
     * {@code WorkItemCommentService.requireHandoffTarget} apply, so the two ends of a handoff
     * agree by construction. No pattern matching on the payload TEXT.
     */
    private boolean addressedTo(WorkItemComment comment, String handle) {
        Map<String, Object> payload = decodePayload(comment.getPayload());
        if (payload == null) {
            return false;
        }
        Object raw = payload.get(WorkItemCommentContract.HANDOFF_TARGET_FIELD);
        return raw instanceof String text && normalizeHandle(text).equals(handle);
    }

    private String normalizeHandle(String handle) {
        return handle == null ? null : handle.trim().toLowerCase(Locale.ROOT);
    }

    // ── Small helpers ─────────────────────────────────────────────────────────

    /** The position the next page of this stream starts at: the last row read, or unchanged. */
    private <T> Long furthest(List<T> rows, java.util.function.Function<T, Long> idOf, Long current) {
        Long furthest = current;
        for (T row : rows) {
            Long id = idOf.apply(row);
            if (id != null && (furthest == null || id > furthest)) {
                furthest = id;
            }
        }
        return furthest == null ? 0L : furthest;
    }

    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }
}
