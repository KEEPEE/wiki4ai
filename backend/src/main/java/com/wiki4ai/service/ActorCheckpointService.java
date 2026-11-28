package com.wiki4ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.CheckpointResumeDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.util.Times;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * WIKI4AI-226: resuming an actor from its newest checkpoint.
 *
 * <h2>The checkpoint is a handoff, not a new table</h2>
 * A checkpoint is an ordinary append-only {@code handoff} comment whose payload carries
 * the typed {@code checkpoint} block ({@link WorkItemCommentContract#CHECKPOINT_FIELD}).
 * That choice is the whole card in one line: the acceptance asks for a handoff that is an
 * <em>object</em> (state, what was done, what remains, where to go next) and for it to be
 * readable by everything that already reads handoffs — the comments list and the inbox
 * mention stream — with their shapes untouched. A new table would have needed a migration
 * (D-105 reservation, a new read path, a new inbox stream) and would have left the
 * checkpoint invisible to the reads agents already use; a new comment kind would have
 * broken the nine-kind locks. A typed payload key gives the structure, the versioning
 * (every save is a new immutable comment), and the existing reads, and a handoff without
 * the block behaves exactly as it did before (D-85).
 *
 * <h2>Why resume is a new read and not a re-interpretation of an old one</h2>
 * {@code GET /work-items/{id}/comments} and {@code inbox_poll} return comments; the card
 * asks for something else — <b>text ready to paste as the opening prompt of a new
 * session in any harness</b>. Rendering that text is a derived read over the newest
 * checkpoint, and a derived read gets its own additive endpoint (D-85: only additions).
 * The GET never advances a cursor and never moves a seen-marker, like every GET here.
 *
 * <h2>Scope and access are the inbox's, reused verbatim</h2>
 * {@link ActorInboxService#requireInboxAccess} is the one door that decides whose
 * checkpoint stream may be read (own actor, or ADMIN; a credential naming no actor is
 * 403). The item scope is the actor's project memberships — the same scope the mention
 * stream of the inbox uses — so resume can never surface a checkpoint from a project the
 * actor is not part of.
 *
 * <h2>The read is bounded, and that is what makes cycles harmless</h2>
 * Resume scans the newest handoffs of the scoped items newest-first, a bounded window of
 * {@value #MAX_SCANNED} comments at most, and stops at the first one that carries a
 * checkpoint addressed to this actor. It never follows references inside a checkpoint —
 * a {@code next} that names another item, or two checkpoints that name each other, is
 * text to this read, not an edge to traverse. A cycle in the data therefore cannot make
 * this read loop, and no read here recurses into another read.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ActorCheckpointService {

    /** Page size of the newest-handoffs scan. */
    private static final int SCAN_PAGE_SIZE = 100;

    /** Upper bound of handoff rows one resume read may scan, newest first. */
    private static final int MAX_SCANNED = 500;

    private final ActorInboxService actorInboxService;
    private final ProjectActorRepository projectActorRepository;
    private final WorkItemRepository workItemRepository;
    private final WorkItemCommentRepository workItemCommentRepository;
    private final ObjectMapper objectMapper;

    /**
     * The newest checkpoint of an actor, plus the resume prompt rendered from it.
     *
     * @param actorId    the actor to resume — access is the inbox's rule, applied first
     * @param workItemId optional: restrict the search to one work item (it must be in
     *                   the actor's scope, or the answer is the same 404 as having no
     *                   checkpoint there)
     * @param username   the authenticated principal
     * @throws com.wiki4ai.exception.AccessDeniedException the credential may not read
     *         this actor's stream (403) — same rule as the inbox
     * @throws EntityNotFoundException the actor has no checkpoint handoff (yet) (404)
     */
    @Transactional(readOnly = true)
    public CheckpointResumeDTO resume(Long actorId, Long workItemId, String username) {
        Actor actor = actorInboxService.requireInboxAccess(actorId, username);
        String handle = actor.getHandle();

        List<Long> projectIds = new ArrayList<>();
        projectActorRepository.findByActorId(actorId)
                .forEach(assignment -> projectIds.add(assignment.getProjectId()));

        List<Long> itemIds;
        if (workItemId != null) {
            // Narrowed to one item — but only inside the actor's projects. An item the
            // actor's membership cannot see answers like having no checkpoint there:
            // the same 404, never a leak of another project's existence.
            List<Long> scoped = projectIds.isEmpty()
                    ? List.of()
                    : workItemRepository.findIdsOfProjects(projectIds);
            if (!scoped.contains(workItemId)) {
                throw new EntityNotFoundException("Actor '" + handle + "' has no checkpoint"
                        + " on work item " + workItemId + "; it is outside the actor's projects"
                        + " or carries no checkpoint block.");
            }
            itemIds = List.of(workItemId);
        } else {
            if (projectIds.isEmpty()) {
                throw new EntityNotFoundException("Actor '" + handle + "' is not a member of any"
                        + " project, so it can hold no checkpoint handoff.");
            }
            itemIds = workItemRepository.findIdsOfProjects(projectIds);
            if (itemIds.isEmpty()) {
                throw new EntityNotFoundException("Actor '" + handle
                        + "' has no checkpoint handoff yet.");
            }
        }

        WorkItemComment found = newestCheckpointHandoff(itemIds, handle);
        if (found == null) {
            throw new EntityNotFoundException("Actor '" + handle + "' has no checkpoint handoff"
                    + (workItemId == null ? "" : " on work item " + workItemId)
                    + "; save one with a handoff comment whose payload carries 'checkpoint'.");
        }

        Map<String, Object> payload = decodePayload(found);
        @SuppressWarnings("unchecked")
        Map<String, Object> checkpoint = (Map<String, Object>) payload.get(
                WorkItemCommentContract.CHECKPOINT_FIELD);
        Object context = payload.get("context");

        return CheckpointResumeDTO.builder()
                .actorHandle(handle)
                .workItemId(found.getWorkItemId())
                .commentId(found.getId())
                .savedAtUtc(Times.utc(found.getCreatedAt()))
                .checkpoint(checkpoint)
                .resumeText(renderResumePrompt(handle, found, checkpoint, context))
                .build();
    }

    /**
     * The newest handoff in the window that carries a checkpoint addressed to this
     * handle. Bounded by {@link #MAX_SCANNED}; references inside the block are never
     * followed, which is why a cycle in checkpoint data cannot hang this read.
     */
    private WorkItemComment newestCheckpointHandoff(List<Long> itemIds, String handle) {
        int pages = MAX_SCANNED / SCAN_PAGE_SIZE;
        for (int page = 0; page < pages; page++) {
            List<WorkItemComment> handoffs = workItemCommentRepository
                    .findByWorkItemIdInAndKindOrderByIdDesc(
                            itemIds, WorkItemComment.KIND_HANDOFF,
                            PageRequest.of(page, SCAN_PAGE_SIZE));
            for (WorkItemComment comment : handoffs) {
                Map<String, Object> payload = decodePayload(comment);
                if (payload.isEmpty()) {
                    continue;
                }
                if (payload.get(WorkItemCommentContract.CHECKPOINT_FIELD) == null) {
                    continue;   // an ordinary handoff — identical behaviour to before 226
                }
                Object to = payload.get(WorkItemCommentContract.HANDOFF_TARGET_FIELD);
                if (handle.equals(to)) {
                    return comment;
                }
            }
            if (handoffs.size() < SCAN_PAGE_SIZE) {
                return null;    // window exhausted before MAX_SCANNED
            }
        }
        return null;
    }

    /** Payload JSON → Map. An unparsable payload (only possible from a direct DB write) is skipped. */
    private Map<String, Object> decodePayload(WorkItemComment comment) {
        String json = comment.getPayload();
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            log.warn("checkpoint-resume: comment {} has an unparsable payload; skipped", comment.getId());
            return Map.of();
        }
    }

    /**
     * The card's deliverable: text ready to paste as the opening prompt of the next
     * session, in any harness. It renders exactly the saved structure — nothing is
     * invented, nothing is dropped: a field the saver wrote appears in the prompt, and
     * {@code remaining} in particular survives the round-trip (the incident this card
     * ends is a handoff that lost "what was still to do" in prose).
     */
    private String renderResumePrompt(String handle, WorkItemComment comment,
                                      Map<String, Object> checkpoint, Object context) {
        StringBuilder sb = new StringBuilder();
        sb.append("Nadväzuješ na predchádzajúcu reláciu ako agent ").append(handle)
                .append(". Toto je checkpoint z ").append(Times.utc(comment.getCreatedAt()))
                .append(" (work item ").append(comment.getWorkItemId())
                .append(", komentár ").append(comment.getId()).append(").\n");
        appendText(sb, "Cieľ / stav", checkpoint.get(WorkItemCommentContract.CHECKPOINT_GOAL_FIELD));
        appendList(sb, "Hotové", checkpoint.get(WorkItemCommentContract.CHECKPOINT_DONE_FIELD));
        appendList(sb, "Rozpracované (vetvy, MR)",
                checkpoint.get(WorkItemCommentContract.CHECKPOINT_IN_PROGRESS_FIELD));
        appendList(sb, "Čo zostáva",
                checkpoint.get(WorkItemCommentContract.CHECKPOINT_REMAINING_FIELD));
        appendText(sb, "Kam ďalej", checkpoint.get(WorkItemCommentContract.CHECKPOINT_NEXT_FIELD));
        appendList(sb, "Otvorené rozhodnutia",
                checkpoint.get(WorkItemCommentContract.CHECKPOINT_OPEN_DECISIONS_FIELD));
        appendList(sb, "Záväzné pravidlá",
                checkpoint.get(WorkItemCommentContract.CHECKPOINT_BINDING_RULES_FIELD));
        appendList(sb, "Odkazy (docs, MR, vety)",
                checkpoint.get(WorkItemCommentContract.CHECKPOINT_DOC_LINKS_FIELD));
        if (context instanceof String text && !text.isBlank()) {
            appendText(sb, "Kontext handoffu", text);
        }
        sb.append("Pokračuj v práci od úseku „Čo zostáva“ a „Kam ďalej“; nič neobnovuj ručne.");
        return sb.toString();
    }

    private static void appendText(StringBuilder sb, String heading, Object value) {
        if (value instanceof String text && !text.isBlank()) {
            sb.append("\n## ").append(heading).append('\n').append(text).append('\n');
        }
    }

    private static void appendList(StringBuilder sb, String heading, Object value) {
        if (!(value instanceof List<?> list) || list.isEmpty()) {
            return;
        }
        sb.append("\n## ").append(heading).append('\n');
        for (Object item : list) {
            sb.append("- ").append(item == null ? "" : String.valueOf(item)).append('\n');
        }
    }
}
