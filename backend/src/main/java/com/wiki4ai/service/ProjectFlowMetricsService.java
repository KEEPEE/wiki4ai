package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ProjectFlowMetricsResponseDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItemChange;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemChangeRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
import com.wiki4ai.util.Deadlines;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The flow metrics of a project (WIKI4AI-270): claim→merge, question→answer and
 * review_requested→review, per actor, over a window — the numbers that say whether
 * the flow changes (semi-linear merge, auto-sync of contracts) made agents faster.
 *
 * <h2>Additive, and why that word is load-bearing here</h2>
 * This service reads the same three tables {@link ProjectThroughputService} folds
 * over — {@code work_item_events} (V21), {@code work_item_comments} (V22, with the
 * {@code answers_question_id} link of V32) and {@code work_item_changes} (V30) — and
 * it changes nothing of that service, of its endpoint, or of the schema. No
 * migration, no stored counter (the D-104 rule): every sample is a pair of rows the
 * trail already appended, and a metric with no pair is {@code null}, never 0.
 *
 * <h2>The window anchors on the END of a pair, exactly as throughput anchors a cycle</h2>
 * WIKI4AI-247 counts a claim→done cycle when the {@code done} transition falls in
 * the window, even when the claim precedes it — the claim is a fact of the trail and
 * the cycle spans its whole distance. The same rule holds here, and the card states
 * it for metric 1: a merge <em>observed</em> in the window is a sample even when the
 * change was registered before it (flagged in {@code claimToMergeLateMirrorSamples},
 * the WIKI4AI-262 convention — {@code work_item_changes} has no {@code mergedAt}, so
 * the row's {@code updated_at} is the only timestamp the trail owns for a merge).
 * The start of a pair — the claim, the question, the {@code review_requested} event
 * — may therefore precede the window; the end (the merge observation, the answer,
 * the review comment, or an expired question's deadline) decides which window a
 * sample belongs to. One sample, one window: the end is unique per pair.
 *
 * <h2>The three pairs, stated exactly</h2>
 * <ol>
 *   <li><b>claim → merge.</b> Start: the card's first {@code claimed} event. End:
 *       the card's <em>last</em> merged change observed in the window — the one with
 *       the latest {@code updated_at} among rows in state {@code merged}. A card
 *       without a merged change is an open card, not a slow one: it is not sampled.
 *       Attributed to the actor of the first claim.</li>
 *   <li><b>question → answer.</b> Start: a {@code question} comment. End: the
 *       earliest {@code decision} comment answering it — the V32
 *       {@code answers_question_id} column, falling back to the payload key of the
 *       same name for a row whose column was never populated. No answer: the
 *       question's own {@code deadline} ends the wait and the sample is flagged in
 *       {@code questionWaitExpiredSamples} — the wait was real and the answer never
 *       came; a deadline in the future is an open question, not a sample. No
 *       deadline and no answer: not sampled. Attributed to the question's author —
 *       the one who waits is the one who asked.</li>
 *   <li><b>review_requested → review.</b> Start: a {@code review_requested} event.
 *       End: the first {@code review} comment on the same card written after that
 *       event. Several requests pair with several reviews in order — each event
 *       takes the nearest following review, and one review comment satisfies exactly
 *       one event; a request with no following review is an open wait, not sampled.
 *       Attributed to the actor of the event — the one whose change asked for the
 *       review, the same registrant rule as {@code mergedMrsAuthored}.</li>
 * </ol>
 *
 * <h2>Three reads per window, not three per card</h2>
 * The events, comments and merged changes of the whole project are each fetched once
 * by the same bulk reads the throughput service uses, then folded per card in memory.
 * A project with a thousand cards costs three queries, not three thousand.
 *
 * <h2>Quantiles</h2>
 * The median is {@link ProjectThroughputService}'s median (the mean of the two
 * middle values for an even count) and p90 is nearest-rank, index
 * {@code ceil(0.9 * n) - 1}: with five samples the p90 is the largest sample.
 * Interpolating between two observed waits would report a wait nobody waited.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectFlowMetricsService {

    /** No {@code from}: the whole trail, the same default as the throughput read. */
    static final LocalDateTime DEFAULT_FROM = LocalDateTime.of(1970, 1, 1, 0, 0, 0);

    private final WorkItemEventRepository workItemEventRepository;
    private final WorkItemCommentRepository workItemCommentRepository;
    private final WorkItemChangeRepository workItemChangeRepository;
    private final WorkItemService workItemService;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ActorRepository actorRepository;
    private final ProjectActorService projectActorService;
    private final RequestActorResolver requestActorResolver;
    private final EffectiveAdmin effectiveAdmin;
    private final ObjectMapper objectMapper;

    /**
     * The flow metrics of one project inside {@code [from, to]} — both bounds UTC,
     * both optional ({@link #DEFAULT_FROM} and now), {@code to} clipped at now.
     */
    @Transactional(readOnly = true)
    public ProjectFlowMetricsResponseDTO flowMetrics(Long projectId, LocalDateTime from, LocalDateTime to,
                                                     String groupRaw, String username) {
        LocalDateTime windowFrom = from == null ? DEFAULT_FROM : from;
        LocalDateTime windowTo = to == null ? LocalDateTime.now() : to;
        if (windowTo.isBefore(windowFrom)) {
            throw new BadRequestException("Parameter 'to' must not be before parameter 'from'");
        }
        String group = normalizeGroup(groupRaw);
        requireFlowMetricsAccess(projectId, username);

        // The same clip the throughput read states: a future upper bound is not a
        // future fact. A deadline past `now` is an expired question; a deadline
        // beyond `now` is an open one, and only the clip makes the two comparable.
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime effectiveTo = windowTo.isAfter(now) ? now : windowTo;

        List<Long> itemIds = workItemService.workItemIdsOfProject(projectId);
        List<WorkItemEvent> events = itemIds.isEmpty()
                ? List.of()
                : workItemEventRepository.findByWorkItemIdInOrderByWorkItemIdAscCreatedAtAscIdAsc(itemIds);
        List<WorkItemComment> comments = itemIds.isEmpty()
                ? List.of()
                : workItemCommentRepository.findByWorkItemIdIn(itemIds);
        List<WorkItemChange> mergedChanges = itemIds.isEmpty()
                ? List.of()
                : workItemChangeRepository.findByWorkItemIdInAndState(itemIds, WorkItemChange.STATE_MERGED);

        Map<Long, List<WorkItemEvent>> eventsByItem = new LinkedHashMap<>();
        for (WorkItemEvent event : events) {
            eventsByItem.computeIfAbsent(event.getWorkItemId(), k -> new ArrayList<>()).add(event);
        }
        Map<Long, List<WorkItemComment>> commentsByItem = new LinkedHashMap<>();
        for (WorkItemComment comment : comments) {
            commentsByItem.computeIfAbsent(comment.getWorkItemId(), k -> new ArrayList<>()).add(comment);
        }
        Map<Long, List<WorkItemChange>> changesByItem = new LinkedHashMap<>();
        for (WorkItemChange change : mergedChanges) {
            changesByItem.computeIfAbsent(change.getWorkItemId(), k -> new ArrayList<>()).add(change);
        }

        Map<Long, Accumulator> byActor = new TreeMap<>();
        Accumulator unattributed = new Accumulator();
        Set<Long> items = new HashSet<>();
        items.addAll(eventsByItem.keySet());
        items.addAll(commentsByItem.keySet());
        items.addAll(changesByItem.keySet());
        for (Long itemId : items) {
            accumulateItem(eventsByItem.getOrDefault(itemId, List.of()),
                    commentsByItem.getOrDefault(itemId, List.of()),
                    changesByItem.getOrDefault(itemId, List.of()),
                    windowFrom, effectiveTo, byActor, unattributed);
        }

        List<ProjectFlowMetricsResponseDTO.Row> rows = buildRows(byActor, unattributed);
        ProjectFlowMetricsResponseDTO.Totals totals = buildTotals(byActor, unattributed);
        log.debug("flow metrics project={} window=[{},{}] items={} rows={}",
                projectId, windowFrom, windowTo, items.size(), rows.size());
        return ProjectFlowMetricsResponseDTO.builder()
                .projectId(projectId)
                .from(windowFrom)
                .to(windowTo)
                .group(group)
                .rows(rows)
                .totals(totals)
                .build();
    }

    // ── the three folds, one card at a time ───────────────────────────────────

    /**
     * One card, three metrics. The card's events arrive already ordered by
     * {@code (created_at, id)} from the bulk read; its comments are sorted here the
     * same way, because the pairing of a question with its answer and of a review
     * request with its review is an ordering statement, and an unordered list cannot
     * make one.
     */
    private void accumulateItem(List<WorkItemEvent> itemEvents, List<WorkItemComment> itemComments,
                                List<WorkItemChange> itemMergedChanges,
                                LocalDateTime windowFrom, LocalDateTime effectiveTo,
                                Map<Long, Accumulator> byActor, Accumulator unattributed) {
        List<WorkItemComment> orderedComments = new ArrayList<>(itemComments);
        orderedComments.sort(Comparator.comparing(WorkItemComment::getCreatedAt,
                        Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(WorkItemComment::getId));

        accumulateClaimToMerge(itemEvents, itemMergedChanges, windowFrom, effectiveTo, byActor, unattributed);
        accumulateQuestionWaits(orderedComments, windowFrom, effectiveTo, byActor, unattributed);
        accumulateReviewWaits(itemEvents, orderedComments, windowFrom, effectiveTo, byActor, unattributed);
    }

    /**
     * Metric 1. The start is the card's first {@code claimed} event — the first
     * claim is the one that started the card, and a later claim after a reap
     * continues the same card rather than restarting its clock. The end is the last
     * merged change observed in the window; a card with no merged change observed in
     * the window is open or unmerged, and neither is a wait anyone measured.
     */
    private void accumulateClaimToMerge(List<WorkItemEvent> itemEvents, List<WorkItemChange> itemMergedChanges,
                                        LocalDateTime windowFrom, LocalDateTime effectiveTo,
                                        Map<Long, Accumulator> byActor, Accumulator unattributed) {
        WorkItemEvent firstClaim = null;
        for (WorkItemEvent event : itemEvents) {
            if (WorkItemEvent.EVENT_CLAIMED.equals(event.getEvent()) && event.getCreatedAt() != null) {
                firstClaim = event;
                break; // the events are ordered: this is the first claim
            }
        }
        if (firstClaim == null) {
            return;
        }
        WorkItemChange lastMerged = null;
        for (WorkItemChange change : itemMergedChanges) {
            LocalDateTime observed = change.getUpdatedAt();
            if (observed == null || observed.isBefore(windowFrom) || observed.isAfter(effectiveTo)) {
                continue;
            }
            if (lastMerged == null || observed.isAfter(lastMerged.getUpdatedAt())
                    || (observed.equals(lastMerged.getUpdatedAt()) && change.getId() > lastMerged.getId())) {
                lastMerged = change;
            }
        }
        if (lastMerged == null) {
            return;
        }
        Accumulator target = firstClaim.getActorId() == null
                ? unattributed
                : byActor.computeIfAbsent(firstClaim.getActorId(), k -> new Accumulator());
        target.claimToMergeSamples.add(secondsBetween(firstClaim.getCreatedAt(), lastMerged.getUpdatedAt()));
        // WIKI4AI-262's flag, one row of it: the change was registered before the
        // window and its merge only observed inside it — a retroactive mirror, a
        // candidate for a wrong window, not a verdict.
        if (lastMerged.getCreatedAt() != null && lastMerged.getCreatedAt().isBefore(windowFrom)) {
            target.claimToMergeLateMirror++;
        }
    }

    /**
     * Metric 2. The answer link is the V32 column first; the payload key
     * {@code answers_question_id} is the same fact as its author wrote it, read as a
     * fallback for a row whose column was never populated. The earliest answer ends
     * the wait — a second decision on an already answered question does not make the
     * agent have waited longer than it did.
     */
    private void accumulateQuestionWaits(List<WorkItemComment> orderedComments,
                                         LocalDateTime windowFrom, LocalDateTime effectiveTo,
                                         Map<Long, Accumulator> byActor, Accumulator unattributed) {
        Map<Long, WorkItemComment> answerByQuestion = new LinkedHashMap<>();
        for (WorkItemComment comment : orderedComments) {
            if (!WorkItemComment.KIND_DECISION.equals(comment.getKind())) {
                continue;
            }
            Long questionId = answeredQuestionIdOf(comment);
            if (questionId != null) {
                answerByQuestion.putIfAbsent(questionId, comment); // ordered: the first answer wins
            }
        }
        for (WorkItemComment question : orderedComments) {
            if (!WorkItemComment.KIND_QUESTION.equals(question.getKind()) || question.getCreatedAt() == null) {
                continue;
            }
            WorkItemComment answer = answerByQuestion.get(question.getId());
            LocalDateTime end;
            boolean expired = false;
            if (answer != null) {
                if (answer.getCreatedAt() == null) {
                    continue;
                }
                end = answer.getCreatedAt();
            } else {
                end = parseDeadline(question.getPayload());
                if (end == null) {
                    continue; // no answer, no deadline: the wait is open, and an open wait is not a sample
                }
                expired = true;
            }
            if (end.isBefore(windowFrom) || end.isAfter(effectiveTo)) {
                continue; // the pair's end anchors the window; this window is not its window
            }
            Accumulator target = question.getAuthorActorId() == null
                    ? unattributed
                    : byActor.computeIfAbsent(question.getAuthorActorId(), k -> new Accumulator());
            target.questionWaitSamples.add(secondsBetween(question.getCreatedAt(), end));
            if (expired) {
                target.questionWaitExpired++;
            }
        }
    }

    /**
     * Metric 3. Requests and reviews are both ordered; each request takes the
     * nearest following review that no earlier request has taken. A review comment
     * satisfies exactly one event, so two requests and one review yield one sample
     * and one open wait — the open one is reported by its absence, not invented.
     */
    private void accumulateReviewWaits(List<WorkItemEvent> itemEvents, List<WorkItemComment> orderedComments,
                                       LocalDateTime windowFrom, LocalDateTime effectiveTo,
                                       Map<Long, Accumulator> byActor, Accumulator unattributed) {
        List<WorkItemEvent> requests = new ArrayList<>();
        for (WorkItemEvent event : itemEvents) {
            if (WorkItemEvent.EVENT_REVIEW_REQUESTED.equals(event.getEvent()) && event.getCreatedAt() != null) {
                requests.add(event);
            }
        }
        if (requests.isEmpty()) {
            return;
        }
        List<WorkItemComment> reviews = new ArrayList<>();
        for (WorkItemComment comment : orderedComments) {
            if (WorkItemComment.KIND_REVIEW.equals(comment.getKind()) && comment.getCreatedAt() != null) {
                reviews.add(comment);
            }
        }
        int reviewIndex = 0;
        for (WorkItemEvent request : requests) {
            while (reviewIndex < reviews.size()
                    && !reviews.get(reviewIndex).getCreatedAt().isAfter(request.getCreatedAt())) {
                reviewIndex++; // a review written before this request answers an earlier one, or nothing
            }
            if (reviewIndex >= reviews.size()) {
                return; // no review left: this request and every later one is an open wait
            }
            WorkItemComment review = reviews.get(reviewIndex);
            reviewIndex++; // one review comment satisfies exactly one event
            LocalDateTime at = review.getCreatedAt();
            if (at.isBefore(windowFrom) || at.isAfter(effectiveTo)) {
                continue;
            }
            Accumulator target = request.getActorId() == null
                    ? unattributed
                    : byActor.computeIfAbsent(request.getActorId(), k -> new Accumulator());
            target.reviewWaitSamples.add(secondsBetween(request.getCreatedAt(), at));
        }
    }

    // ── the payload facts the pairing needs ───────────────────────────────────

    /**
     * The question a {@code decision} answers: the V32 column first — it is the
     * indexed, canonical form of the link — and the payload key
     * {@code answers_question_id} as the fallback, because the payload is what the
     * author wrote and the column is what the service derived from it.
     */
    private Long answeredQuestionIdOf(WorkItemComment comment) {
        if (comment.getAnswersQuestionId() != null) {
            return comment.getAnswersQuestionId();
        }
        JsonNode value = payloadNode(comment.getPayload(), WorkItemCommentService.ANSWERS_QUESTION_FIELD);
        return value != null && value.isNumber() && value.asLong() > 0 ? value.asLong() : null;
    }

    /**
     * The question's own deadline as a UTC {@code LocalDateTime}, or null when the
     * payload carries no readable one. {@link Deadlines} is the codebase's one
     * parser for this value — a plain date means the end of that day in UTC, an
     * offset or {@code Z} names an instant — widened here by the one spelling the
     * card names and {@link Deadlines} does not accept: a naive date-time, read as
     * wall clock in UTC, the zone of every column here (SPEC rule 11b).
     */
    private LocalDateTime parseDeadline(String payload) {
        JsonNode value = payloadNode(payload, WorkItemCommentContract.QUESTION_DEADLINE_FIELD);
        if (value == null || !value.isTextual()) {
            return null;
        }
        String text = value.asText();
        Instant instant = Deadlines.parse(text);
        if (instant != null) {
            return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        }
        try {
            return LocalDateTime.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private JsonNode payloadNode(String payload, String field) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(payload).get(field);
        } catch (Exception e) {
            // A payload that is not JSON is a broken row, not a crash of a read-only
            // measurement: the fold continues and the pair simply does not form.
            return null;
        }
    }

    // ── access, group, quantiles: the throughput conventions, restated not touched ─

    /**
     * The same rule as {@code requireThroughputAccess}, restated not touched: owner,
     * ADMIN (only on a credential that may carry it, WIKI4AI-141), or an actor with
     * at least the viewer role; a foreign private project is a 404, because its
     * existence is not this caller's fact to learn.
     */
    private void requireFlowMetricsAccess(Long projectId, String username) {
        if (projectId == null) {
            throw new EntityNotFoundException("Project not found with id: null");
        }
        User user = resolveUser(username);
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new EntityNotFoundException("Project not found with id: " + projectId));
        if (Project.VISIBILITY_PRIVATE.equals(project.getVisibility())) {
            boolean isOwner = project.getOwner() != null && user != null
                    && user.getId() != null && user.getId().equals(project.getOwner().getId());
            if (!isOwner && !effectiveAdmin.mayActAsAdmin(user)) {
                throw new EntityNotFoundException("Project not found with id: " + projectId);
            }
        }
        if (effectiveAdmin.mayActAsAdmin(user)) {
            return;
        }
        if (project.getOwner() != null && user != null && user.getId() != null
                && user.getId().equals(project.getOwner().getId())) {
            return;
        }
        Long actorId = requestActorResolver.currentAttributionActorId(username);
        if (actorId != null && projectActorService.hasAtLeast(project.getId(), actorId,
                ProjectActor.ROLE_VIEWER)) {
            return;
        }
        throw new AccessDeniedException("Project flow metrics may be read only by the project's"
                + " owner, an ADMIN user, or an actor holding at least the '"
                + ProjectActor.ROLE_VIEWER + "' role in it");
    }

    /** The same anonymous refusal as the throughput read. */
    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    private static String normalizeGroup(String groupRaw) {
        if (groupRaw == null || groupRaw.isBlank() || ProjectFlowMetricsResponseDTO.GROUP_ACTOR.equals(groupRaw)) {
            return ProjectFlowMetricsResponseDTO.GROUP_ACTOR;
        }
        if (ProjectFlowMetricsResponseDTO.GROUP_ACTOR.equalsIgnoreCase(groupRaw.trim())) {
            return ProjectFlowMetricsResponseDTO.GROUP_ACTOR;
        }
        throw new BadRequestException("Parameter 'group' must be '"
                + ProjectFlowMetricsResponseDTO.GROUP_ACTOR + "'; got '" + groupRaw + "'");
    }

    private List<ProjectFlowMetricsResponseDTO.Row> buildRows(Map<Long, Accumulator> byActor,
                                                              Accumulator unattributed) {
        List<Long> actorIds = new ArrayList<>(byActor.keySet());
        Map<Long, String> handles = new LinkedHashMap<>();
        for (Actor actor : actorRepository.findAllById(actorIds)) {
            handles.put(actor.getId(), actor.getHandle());
        }
        List<ProjectFlowMetricsResponseDTO.Row> rows = new ArrayList<>();
        for (Long actorId : actorIds) {
            Accumulator acc = byActor.get(actorId);
            if (acc.isMeaningful()) {
                rows.add(toRow(actorId, handles.get(actorId), acc));
            }
        }
        if (unattributed.isMeaningful()) {
            rows.add(toRow(null, null, unattributed));
        }
        return rows;
    }

    private static ProjectFlowMetricsResponseDTO.Row toRow(Long actorId, String handle, Accumulator acc) {
        return ProjectFlowMetricsResponseDTO.Row.builder()
                .actorId(actorId)
                .actorHandle(handle)
                .claimToMergeSamples(acc.claimToMergeSamples.size())
                .claimToMergeMedianSeconds(median(acc.claimToMergeSamples))
                .claimToMergeP90Seconds(p90(acc.claimToMergeSamples))
                .claimToMergeLateMirrorSamples(acc.claimToMergeLateMirror)
                .questionWaitSamples(acc.questionWaitSamples.size())
                .questionWaitMedianSeconds(median(acc.questionWaitSamples))
                .questionWaitP90Seconds(p90(acc.questionWaitSamples))
                .questionWaitExpiredSamples(acc.questionWaitExpired)
                .reviewWaitSamples(acc.reviewWaitSamples.size())
                .reviewWaitMedianSeconds(median(acc.reviewWaitSamples))
                .reviewWaitP90Seconds(p90(acc.reviewWaitSamples))
                .build();
    }

    private ProjectFlowMetricsResponseDTO.Totals buildTotals(Map<Long, Accumulator> byActor,
                                                             Accumulator unattributed) {
        List<Accumulator> all = new ArrayList<>(byActor.values());
        all.add(unattributed);
        List<Double> claimToMerge = new ArrayList<>();
        List<Double> questionWait = new ArrayList<>();
        List<Double> reviewWait = new ArrayList<>();
        long lateMirror = 0;
        long expired = 0;
        for (Accumulator acc : all) {
            claimToMerge.addAll(acc.claimToMergeSamples);
            questionWait.addAll(acc.questionWaitSamples);
            reviewWait.addAll(acc.reviewWaitSamples);
            lateMirror += acc.claimToMergeLateMirror;
            expired += acc.questionWaitExpired;
        }
        return ProjectFlowMetricsResponseDTO.Totals.builder()
                .actorCount(byActor.size())
                .claimToMergeSamples(claimToMerge.size())
                .claimToMergeMedianSeconds(median(claimToMerge))
                .claimToMergeP90Seconds(p90(claimToMerge))
                .claimToMergeLateMirrorSamples(lateMirror)
                .questionWaitSamples(questionWait.size())
                .questionWaitMedianSeconds(median(questionWait))
                .questionWaitP90Seconds(p90(questionWait))
                .questionWaitExpiredSamples(expired)
                .reviewWaitSamples(reviewWait.size())
                .reviewWaitMedianSeconds(median(reviewWait))
                .reviewWaitP90Seconds(p90(reviewWait))
                .build();
    }

    /** The median of {@link ProjectThroughputService}: mean of the two middle values for an even count. */
    private static Double median(List<Double> samples) {
        if (samples.isEmpty()) {
            return null; // no sample is no median: 0 would claim a wait of zero length where nothing was observed
        }
        List<Double> sorted = new ArrayList<>(samples);
        sorted.sort(Comparator.naturalOrder());
        int mid = sorted.size() / 2;
        if (sorted.size() % 2 == 1) {
            return sorted.get(mid);
        }
        return (sorted.get(mid - 1) + sorted.get(mid)) / 2.0;
    }

    /**
     * p90 nearest-rank: over the ascending samples the index is
     * {@code ceil(0.9 * n) - 1}. Five samples put the p90 on the largest — the rank
     * is an observation, and an interpolated quantile would name a wait nobody waited.
     */
    private static Double p90(List<Double> samples) {
        if (samples.isEmpty()) {
            return null;
        }
        List<Double> sorted = new ArrayList<>(samples);
        sorted.sort(Comparator.naturalOrder());
        int index = (int) Math.ceil(0.9 * sorted.size()) - 1;
        if (index < 0) {
            index = 0;
        }
        if (index >= sorted.size()) {
            index = sorted.size() - 1;
        }
        return sorted.get(index);
    }

    private static double secondsBetween(LocalDateTime from, LocalDateTime to) {
        double seconds = Duration.between(from, to).toNanos() / 1_000_000_000.0;
        return seconds < 0 ? 0.0 : seconds;
    }

    /** The running samples of one actor while the cards are folded. */
    private static final class Accumulator {
        final List<Double> claimToMergeSamples = new ArrayList<>();
        long claimToMergeLateMirror;
        final List<Double> questionWaitSamples = new ArrayList<>();
        long questionWaitExpired;
        final List<Double> reviewWaitSamples = new ArrayList<>();

        boolean isMeaningful() {
            return !claimToMergeSamples.isEmpty() || !questionWaitSamples.isEmpty()
                    || !reviewWaitSamples.isEmpty();
        }
    }
}
