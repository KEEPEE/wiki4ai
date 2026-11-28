package com.wiki4ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ProjectEventDTO;
import com.wiki4ai.dto.ProjectEventFeedResponseDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
import com.wiki4ai.repository.WorkItemRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The project event feed of WIKI4AI-222: one chronological, cursor-paginated view
 * of everything that happened in a project, for an observer that is not a party to
 * the work (a watchdog, an owner).
 *
 * <h2>Why two streams and not one table</h2>
 * The card names claim, renew, reap, status, comment, mention and handoff. The
 * first four are rows of {@code work_item_events} (V21); comment, mention and
 * handoff are rows of {@code work_item_comments} (V22) — the audit trail never
 * grew comment rows, and inventing them now would rewrite history or fork the
 * comment write path, neither of which this additive card may do. So the feed
 * reads both append-only tables and merges them, exactly as the actor inbox
 * (WIKI4AI-152) merges its streams: chronological by {@code created_at}, id only
 * as tie-break, and one opaque cursor carrying one keyset position per stream.
 * No migration, no new repository query: the keyset reads of both tables already
 * exist from WIKI4AI-153.
 *
 * <h2>Monotonicity</h2>
 * Within each stream the cursor is a keyset position on the table's own id, so a
 * row is returned exactly once per stream and two calls with an unchanged cursor
 * and no new rows return nothing (the AC). Across streams the order is the
 * chronological one the inbox uses — two independent id sequences are not one
 * sequence, and pretending otherwise would order an event against a comment by
 * two numbers that count unrelated things.
 *
 * <h2>The reaper as an actor of the feed</h2>
 * The AC asks that a reaped lease appear as an event with actor
 * {@code system/reaper}. The stored row attributes {@code lease_expired} and
 * {@code stale_claim_cleared} to the actor whose lease or claim was lost — that
 * is what the inbox's "items that slipped away" stream filters by, and it is not
 * rewritten. The feed instead projects: {@code actorHandle} becomes
 * {@code system/reaper} (the sweep is the doer; it carries no credential), and
 * the attributed actor moves to {@code subjectActorId} / {@code subjectActorHandle}
 * (the subject). Nothing is invented: both names come from the row and the event
 * vocabulary, and the mapping is decided here, in memory, not in a query name.
 *
 * <h2>GET never advances anything</h2>
 * There is no marker on this feed. The cursor is the caller's own position and
 * the server only ever decodes and re-encodes it (same rule as the inbox GET).
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ProjectEventFeedService {

    /** Stream of {@code work_item_events} rows. */
    public static final String STREAM_EVENT = "event";
    /** Stream of {@code work_item_comments} rows. */
    public static final String STREAM_COMMENT = "comment";

    private static final List<String> STREAMS = List.of(STREAM_EVENT, STREAM_COMMENT);

    /**
     * The cursor shape: one decimal keyset position per stream. Same encoding
     * convention as the inbox cursor of WIKI4AI-152 — Base64URL over
     * {@code name:<id>} pairs, opaque to the client, decided by the server.
     */
    private static final Pattern CURSOR_PATTERN = Pattern.compile(
            "^event:(0|[1-9][0-9]{0,18}),comment:(0|[1-9][0-9]{0,18})$");

    private static final int MAX_CURSOR_LENGTH = 256;
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 50;

    /**
     * The events the lease reaper produces ({@code WorkItemLeaseReaper} →
     * {@code WorkItemService.releaseExpiredLeases/clearStaleClaims}). Both are
     * constants of {@link WorkItemEvent}, not invented here.
     */
    private static final Set<String> REAPER_EVENTS = Set.of(
            WorkItemEvent.EVENT_LEASE_EXPIRED,
            WorkItemEvent.EVENT_STALE_CLAIM_CLEARED);

    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE = new TypeReference<>() {
    };

    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ActorRepository actorRepository;
    private final WorkItemRepository workItemRepository;
    private final WorkItemEventRepository workItemEventRepository;
    private final WorkItemCommentRepository workItemCommentRepository;
    private final ProjectActorService projectActorService;
    private final RequestActorResolver requestActorResolver;
    /**
     * WIKI4AI-141: private-project visibility and the ADMIN bypass of the feed gate are
     * authorization decisions; both run through {@link EffectiveAdmin#mayActAsAdmin} so
     * an agent token of an ADMIN owner without the admin scope cannot read a feed it
     * has no project role in.
     */
    private final EffectiveAdmin effectiveAdmin;
    private final ObjectMapper objectMapper;

    /**
     * One page of a project's feed.
     *
     * @param projectId the project observed
     * @param cursor    the opaque cursor of the previous page, or null for the first
     * @param limit     page size per stream; null means 50; must be 1..50
     * @param username  the authenticated caller
     * @return the merged, chronological page and the cursor of the next one
     * @throws EntityNotFoundException  the project does not exist, or is a private
     *                                  project of somebody else (404)
     * @throws AccessDeniedException    the caller may not observe this project (403)
     * @throws BadRequestException      a malformed cursor or a limit outside 1..50 (400)
     */
    public ProjectEventFeedResponseDTO getFeed(Long projectId, String cursor, Integer limit,
                                               String username) {
        // Request shape before identity — the inbox order, kept identical on purpose:
        // a malformed request is malformed for everyone and never reaches the database.
        int effectiveLimit = requireLimit(limit);
        Map<String, Long> after = decodeCursor(cursor);
        requireFeedAccess(projectId, username);

        List<Long> itemIds = workItemRepository.findIdsOfProjects(List.of(projectId));

        List<WorkItemEvent> events = itemIds.isEmpty()
                ? List.of()
                : workItemEventRepository.findByWorkItemIdInAndIdGreaterThanOrderByIdAsc(
                        itemIds, after.get(STREAM_EVENT), PageRequest.of(0, effectiveLimit));
        List<WorkItemComment> comments = itemIds.isEmpty()
                ? List.of()
                : workItemCommentRepository.findByWorkItemIdInAndIdGreaterThanOrderByIdAsc(
                        itemIds, after.get(STREAM_COMMENT), PageRequest.of(0, effectiveLimit));

        // WIKI4AI-217: a retracted comment is withdrawn from the feed too — an observer
        // must not keep re-reading a statement its author pulled back. The filter runs
        // over rows ALREADY read; the cursor still advances over every row scanned.
        Set<Long> retracted = retractedIdsOf(comments);

        Map<Long, String> handles = handlesOf(referencedActorIds(events, comments));
        Map<Long, String> titles = titlesOf(referencedItemIds(events, comments));

        List<ProjectEventDTO> items = new ArrayList<>();
        events.forEach(event -> items.add(toEventDTO(event, handles, titles)));
        comments.stream()
                .filter(comment -> !retracted.contains(comment.getId()))
                .forEach(comment -> items.add(toCommentDTO(comment, handles, titles)));
        items.sort(Comparator.comparing(ProjectEventDTO::getCreatedAt,
                        Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ProjectEventDTO::getStream)
                .thenComparing(ProjectEventDTO::getId));

        Map<String, Long> next = new LinkedHashMap<>(after);
        next.put(STREAM_EVENT, furthest(events, WorkItemEvent::getId, after.get(STREAM_EVENT)));
        next.put(STREAM_COMMENT, furthest(comments, WorkItemComment::getId, after.get(STREAM_COMMENT)));

        return ProjectEventFeedResponseDTO.builder()
                .items(items)
                .nextCursor(encodeCursor(next))
                .limit(effectiveLimit)
                .totalElements(items.size())
                .build();
    }

    // ── Access (SPEC rule 7: the rule lives here, once) ─────────────────────────

    /**
     * Who may read a project's feed.
     * <ol>
     *   <li>a project that does not exist, or a private project of somebody else →
     *   <b>404</b> — the visibility rule of {@code WorkItemQueueService}, unchanged;</li>
     *   <li>an ADMIN user, or the project's owner → <b>200</b>;</li>
     *   <li>a caller whose verified actor holds at least {@code viewer} in the project
     *   → <b>200</b>. One step looser than the timeline's {@code worker}: the card's
     *   consumer is a read-role watchdog, and the feed is a pure read that names no
     *   secret — the audit payload never carries a claim token (V21).</li>
     *   <li>anybody else → <b>403</b>: a public project the caller has no role in is
     *   not theirs to observe (the feed names actors, same strictness as the timeline
     *   and comments on that axis).</li>
     * </ol>
     */
    private void requireFeedAccess(Long projectId, String username) {
        if (projectId == null) {
            throw new EntityNotFoundException("Project not found with id: null");
        }
        User user = resolveUser(username);
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new EntityNotFoundException("Project not found with id: " + projectId));
        if (Project.VISIBILITY_PRIVATE.equals(project.getVisibility())) {
            boolean isOwner = project.getOwner() != null && user != null
                    && user.getId() != null && user.getId().equals(project.getOwner().getId());
            // WIKI4AI-141: the ADMIN half requires a credential that may carry the role.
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
        throw new AccessDeniedException("The project event feed may be read only by the project's"
                + " owner, an ADMIN user, or an actor holding at least the '"
                + ProjectActor.ROLE_VIEWER + "' role in it");
    }

    // ── Cursor ──────────────────────────────────────────────────────────────────

    /** Decode the opaque cursor into its two stream positions; every failure is a 400 naming 'cursor'. */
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
            throw new BadRequestException("Parameter 'cursor' is not a valid project feed cursor");
        }
        Matcher matcher = CURSOR_PATTERN.matcher(decoded);
        if (!matcher.matches()) {
            throw new BadRequestException("Parameter 'cursor' is not a valid project feed cursor");
        }
        positions.put(STREAM_EVENT, Long.parseLong(matcher.group(1)));
        positions.put(STREAM_COMMENT, Long.parseLong(matcher.group(2)));
        return positions;
    }

    /** Encode the two positions back into the opaque cursor the client returns. */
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

    /** Page size: default 50, ceiling 50, anything outside 1..50 is a 400 naming 'limit'. */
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

    // ── Scope and annotation helpers (one query each, never one per row) ───────

    /** Ids of comments retracted (WIKI4AI-217) by any comment of the touched items; whole-key match on decoded JSON. */
    private Set<Long> retractedIdsOf(List<WorkItemComment> comments) {
        Set<Long> itemIds = new LinkedHashSet<>();
        comments.forEach(comment -> itemIds.add(comment.getWorkItemId()));
        if (itemIds.isEmpty()) {
            return Set.of();
        }
        Set<Long> retracted = new HashSet<>();
        for (WorkItemComment comment : workItemCommentRepository.findByWorkItemIdIn(itemIds)) {
            Map<String, Object> payload = decodePayload(comment.getPayload());
            if (payload == null) {
                continue;
            }
            Object raw = payload.get(WorkItemCommentService.RETRACTS_FIELD);
            if (raw instanceof Number n && n.longValue() > 0) {
                retracted.add(n.longValue());
            }
        }
        return retracted;
    }

    private Set<Long> referencedActorIds(List<WorkItemEvent> events, List<WorkItemComment> comments) {
        Set<Long> ids = new LinkedHashSet<>();
        events.forEach(event -> {
            if (event.getActorId() != null) {
                ids.add(event.getActorId());
            }
        });
        comments.forEach(comment -> {
            if (comment.getAuthorActorId() != null) {
                ids.add(comment.getAuthorActorId());
            }
        });
        return ids;
    }

    private Set<Long> referencedItemIds(List<WorkItemEvent> events, List<WorkItemComment> comments) {
        Set<Long> ids = new LinkedHashSet<>();
        events.forEach(event -> ids.add(event.getWorkItemId()));
        comments.forEach(comment -> ids.add(comment.getWorkItemId()));
        return ids;
    }

    private Map<Long, String> handlesOf(Collection<Long> actorIds) {
        if (actorIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> handles = new LinkedHashMap<>();
        actorRepository.findAllById(actorIds)
                .forEach(actor -> handles.put(actor.getId(), actor.getHandle()));
        return handles;
    }

    private Map<Long, String> titlesOf(Collection<Long> itemIds) {
        if (itemIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> titles = new LinkedHashMap<>();
        workItemRepository.findAllById(itemIds)
                .forEach(item -> titles.put(item.getId(), item.getTitle()));
        return titles;
    }

    // ── Conversion ──────────────────────────────────────────────────────────────

    private ProjectEventDTO toEventDTO(WorkItemEvent event, Map<Long, String> handles,
                                       Map<Long, String> titles) {
        boolean reaper = REAPER_EVENTS.contains(event.getEvent());
        return ProjectEventDTO.builder()
                .stream(STREAM_EVENT)
                .id(event.getId())
                .workItemId(event.getWorkItemId())
                .workItemTitle(titles.get(event.getWorkItemId()))
                .kind(event.getEvent())
                .actorHandle(reaper ? ProjectEventDTO.SYSTEM_REAPER : handles.get(event.getActorId()))
                .subjectActorId(reaper ? event.getActorId() : null)
                .subjectActorHandle(reaper ? handles.get(event.getActorId()) : null)
                .fromStatus(event.getFromStatus())
                .toStatus(event.getToStatus())
                .payload(decodePayload(event.getPayload()))
                .createdAt(event.getCreatedAt())
                .build();
    }

    private ProjectEventDTO toCommentDTO(WorkItemComment comment, Map<Long, String> handles,
                                         Map<Long, String> titles) {
        Map<String, Object> payload = decodePayload(comment.getPayload());
        String toHandle = null;
        if (WorkItemComment.KIND_HANDOFF.equals(comment.getKind()) && payload != null) {
            Object raw = payload.get(WorkItemCommentContract.HANDOFF_TARGET_FIELD);
            if (raw instanceof String text) {
                toHandle = text;
            }
        }
        return ProjectEventDTO.builder()
                .stream(STREAM_COMMENT)
                .id(comment.getId())
                .workItemId(comment.getWorkItemId())
                .workItemTitle(titles.get(comment.getWorkItemId()))
                .kind(comment.getKind())
                .actorHandle(handles.get(comment.getAuthorActorId()))
                .toHandle(toHandle)
                .body(comment.getBody())
                .payload(payload)
                .createdAt(comment.getCreatedAt())
                .build();
    }

    /** Payload JSON as a map, or null — an odd stored row never takes down a feed read. */
    private Map<String, Object> decodePayload(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(payload, PAYLOAD_TYPE);
        } catch (Exception e) {
            log.warn("Project feed: payload of a row is not a JSON object and is reported"
                    + " without it: {}", e.getMessage());
            return null;
        }
    }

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
