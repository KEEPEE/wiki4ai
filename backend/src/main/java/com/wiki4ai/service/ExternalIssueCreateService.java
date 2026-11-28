package com.wiki4ai.service;

import com.wiki4ai.dto.ExternalIssueCreateRequestDTO;
import com.wiki4ai.dto.WorkItemDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.external.ExternalIssueAdapter;
import com.wiki4ai.external.ExternalIssueDraft;
import com.wiki4ai.external.ExternalIssueRef;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.live.ExternalAdapterRegistry;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

/**
 * WIKI4AI-237 gap A: the stack form's „vytvoriť Jira úlohu cez adaptér".
 *
 * <h2>What 231 MR3 left out, and what this closes</h2>
 * The 231 write half could move an issue the item already pointed at and carry a
 * {@code result} comment to it. Nothing could produce that issue. A human adding
 * an item to the stack therefore had to open the tracker by hand, copy the title
 * and the description, and paste the key back into the form. This service is the
 * missing verb of the same adapter: {@link ExternalIssueAdapter#create}, called
 * server-side, with the tracker credential still living only in configuration.
 *
 * <h2>The order of the two writes, and why it is this order</h2>
 * The tracker is written first, the wiki second. The reverse would bind a ref
 * that does not exist and let the drift surface call it {@code ISSUE_NOT_FOUND}
 * forever. Writing the tracker first has a cost, and it is stated rather than
 * hidden: if the bind then fails (the ref is already taken by another item —
 * {@code external_ref} is globally unique), the tracker holds an issue that
 * nothing links to. That is the honest outcome of two systems with no shared
 * transaction, so the failure message names the created ref and says the issue
 * exists in the tracker unlinked, which is exactly what a human needs to finish
 * the job by hand. No half-binding is left behind in wiki4ai.
 *
 * <h2>The bind goes through the item's own update door</h2>
 * Not a repository write. {@link WorkItemService#updateWorkItem} owns the
 * uniqueness check, the optimistic lock and the audit trail, so binding an
 * external ref is audited like any other field change (WIKI4AI-237 §3) instead
 * of becoming a second, unaudited path to the same column.
 *
 * <h2>Not transactional, deliberately</h2>
 * A tracker call is an HTTP request with its own 15-second timeout. Holding a
 * database transaction open across it would hold a connection and a row lock
 * for the whole round trip, and would still not make the tracker part of the
 * commit. The wiki-side write is one transaction of its own, inside
 * {@code updateWorkItem}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExternalIssueCreateService {

    /** Machine token of the 409 naming an item that is already bound. */
    public static final String ALREADY_BOUND = "ALREADY_BOUND";

    private final WorkItemService workItemService;
    private final ExternalAdapterRegistry adapters;
    private final ProjectRepository projectRepository;
    private final ProjectActorService projectActorService;
    private final RequestActorResolver requestActorResolver;
    private final UserRepository userRepository;

    /**
     * WIKI4AI-141: the ADMIN branch of {@link #requireStackManage} — an agent token of
     * an ADMIN owner without the admin scope can no longer file tracker issues.
     */
    private final EffectiveAdmin effectiveAdmin;

    /** The created issue and the item it is now bound to. */
    public record CreateResult(Long workItemId, String externalRef, String source,
                               String projectRef, WorkItemDTO item) {
    }

    public CreateResult createForWorkItem(Long workItemId,
                                          ExternalIssueCreateRequestDTO request,
                                          String username) {
        if (request == null || request.getSource() == null || request.getSource().isBlank()) {
            throw new BadRequestException("source is required — 'jira' or 'github'. "
                    + "wiki4ai does not guess which tracker an issue is filed into.");
        }
        ExternalSource source = ExternalSource.fromKey(request.getSource());
        if (source == null) {
            throw new BadRequestException("unknown tracker source '" + request.getSource()
                    + "' — the adapters this instance speaks are: jira, github");
        }
        if (request.getProjectRef() == null || request.getProjectRef().isBlank()) {
            throw new BadRequestException("projectRef is required — the tracker project the"
                    + " issue is filed into (a Jira project key like 'SMOKE', a GitHub"
                    + " repository like 'owner/repo')");
        }
        String projectRef = request.getProjectRef().trim();

        // Visibility first: a foreign private item is 404 and its existence is
        // not revealed, exactly like GET. Then the card's §6 role gate.
        WorkItemDTO item = workItemService.getWorkItem(workItemId, username);
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new AccessDeniedException(
                        "Authentication required to create a tracker issue"));
        requireStackManage(item.getProjectId(), user, username);

        if (item.getExternalRef() != null && !item.getExternalRef().isBlank()) {
            throw new IllegalArgumentException(ALREADY_BOUND + ": work item " + workItemId
                    + " is already bound to '" + item.getExternalRef() + "'. One item binds"
                    + " one tracker issue; change the binding on PUT /work-items/" + workItemId
                    + " instead of creating a second issue. Nothing was created.");
        }

        // The adapter is built per (source, project) so the project's own status
        // mapping travels with it. An unconfigured tracker is an explicit 503
        // naming the property to set — never a silent skip.
        ExternalIssueAdapter adapter = adapters.adapterFor(source, item.getProjectId());

        ExternalIssueRef created = adapter.create(new ExternalIssueDraft(source, projectRef,
                item.getTitle(), item.getBody(), request.getIssueType()));
        String ref = adapter.formatRef(created);

        try {
            WorkItemDTO updated = workItemService.updateWorkItem(workItemId,
                    com.wiki4ai.dto.WorkItemRequestDTO.builder()
                            .externalRef(ref)
                            .reason("created tracker issue " + ref + " in '" + projectRef
                                    + "' via the " + source.key() + " adapter")
                            .build(),
                    username);
            log.info("external issue created: item={} source={} ref={}", workItemId,
                    source.key(), ref);
            return new CreateResult(workItemId, ref, source.key(), projectRef, updated);
        } catch (org.springframework.security.access.AccessDeniedException
                 | jakarta.persistence.EntityNotFoundException refused) {
            // A refusal of the wiki-side write keeps its own status: the caller
            // is not told "the tracker issue exists and is unlinked" when the
            // wiki simply refused the write for a reason it can act on.
            throw refused;
        } catch (RuntimeException failure) {
            // The tracker already holds the issue. Saying so, with the ref, is
            // the difference between a recoverable situation and a lost issue.
            throw new IllegalArgumentException("the " + source.key() + " issue " + ref
                    + " WAS created in '" + projectRef + "' but could not be bound to work item "
                    + workItemId + ": " + failure.getMessage() + " — bind it by hand on PUT"
                    + " /api/v1/work-items/" + workItemId + " with {\"externalRef\": \"" + ref
                    + "\"} or delete the tracker issue.", failure);
        }
    }

    /** Owner, ADMIN user, or an actor with at least 'planner' — the card's §6. */
    private void requireStackManage(Long projectId, User user, String username) {
        Project project = projectRepository.findById(projectId).orElse(null);
        boolean isOwner = project != null && project.getOwner() != null
                && user.getId() != null && user.getId().equals(project.getOwner().getId());
        if (isOwner || effectiveAdmin.mayActAsAdmin(user)) {
            return;
        }
        Long actorId = requestActorResolver.currentAttributionActorId(username);
        if (projectActorService.hasAtLeast(projectId, actorId, ProjectActor.ROLE_PLANNER)) {
            return;
        }
        throw new AccessDeniedException("Only the project owner, an ADMIN user, or an actor with"
                + " at least the '" + ProjectActor.ROLE_PLANNER + "' role can create a tracker"
                + " issue for a work item (WIKI4AI-237 §6: a worker may propose, not file)");
    }
}
