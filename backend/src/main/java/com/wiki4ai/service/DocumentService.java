package com.wiki4ai.service;

import com.wiki4ai.dto.ContentEditDTO;
import com.wiki4ai.dto.DocumentContentDTO;
import com.wiki4ai.dto.DocumentCreateDTO;
import com.wiki4ai.dto.DocumentDTO;
import com.wiki4ai.dto.DocumentSummaryDTO;
import com.wiki4ai.dto.DocumentUpdateDTO;
import com.wiki4ai.config.SearchProperties;
import com.wiki4ai.dto.GlobalSearchResultDTO;
import com.wiki4ai.dto.ReorderRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.exception.ContentEditException;
import com.wiki4ai.exception.DocumentVersionConflictException;
import com.wiki4ai.model.Document;
import com.wiki4ai.model.Permission;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.DocumentRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.OptimisticLockException;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Service layer for Document business logic.
 * Handles CRUD operations, document linking, and content management.
 * All mutating methods enforce RBAC permissions via PermissionService.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@EnableConfigurationProperties(SearchProperties.class)
public class DocumentService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DocumentService.class);

    /** Reciprocal Rank Fusion constant — standard value, dampens rank differences. */
    private static final int RRF_K = 60;
    /** Max vector hits fused into the hybrid result per search. */
    private static final int VECTOR_TOP_N = 20;

    private final DocumentRepository documentRepository;
    private final ProjectRepository projectRepository;
    private final MarkdownService markdownService;
    private final PermissionService permissionService;
    private final EmbeddingService embeddingService;
    /**
     * WIKI4AI-197 commit 17: a save records the intent to embed and the embed runs after
     * the commit, so no document transaction is ever held open across an HTTP call.
     * {@code embeddingService} stays because hybrid search needs the client synchronously;
     * only the write path moved.
     */
    private final EmbeddingQueueService embeddingQueueService;
    private final SearchProperties searchProperties;
    private final UserRepository userRepository;

    /**
     * WIKI4AI-134: the only source of the audit actor columns. It reads the
     * authenticated request context — never the request body, a query parameter
     * or a header — so a client cannot name the actor a write is attributed to.
     */
    private final RequestActorResolver requestActorResolver;

    /**
     * WIKI4AI-234: the secret guard runs before every guarded document write
     * (create/update/patch). One direction only — the guard reads vault material,
     * never documents — so no dependency cycle.
     */
    private final SecretGuardService secretGuardService;
    /**
     * WIKI4AI-141: private-record visibility is an authorization decision. The ADMIN
     * half of {@link #canSeePrivate} and of the list/search "sees all" filter now
     * requires a credential that may carry the role — a {@code read}-scope agent token
     * of an ADMIN owner no longer sees other users' private projects and documents.
     */
    private final EffectiveAdmin effectiveAdmin;

    // ── Visibility (WIKI4AI-99) ───────────────────────────────────────────────
    // PRIVATE documents are visible only to their owner and ADMIN users — even
    // inside a public project. For everyone else they are reported as 404 /
    // absent from lists and search so that existence is not revealed. A document
    // inside a PRIVATE project is additionally gated by the project itself (the
    // project check runs first). Public documents keep the exact pre-privacy
    // behaviour, including the existing project_permissions sharing.

    /**
     * Resolve the requesting user from the authenticated username.
     * Returns null for anonymous callers (public GET endpoints / test mode with
     * security disabled) — they only ever see public records.
     */
    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    /**
     * Whether the given user may see a private record (project or document):
     * its owner or an ADMIN — and since WIKI4AI-141 only when the credential of the
     * current request may carry that role (human session or {@code admin}-scope token).
     */
    private boolean canSeePrivate(Long ownerId, Role userRole, Long userId) {
        if (userId == null) {
            return false;
        }
        boolean isOwner = ownerId != null && userId.equals(ownerId);
        return isOwner || (userRole == Role.ADMIN && effectiveAdmin.credentialMayCarryAdmin());
    }

    /**
     * Enforce the visibility rule for a single document. Public documents pass
     * for everyone; private documents only for their owner or an ADMIN. Other
     * callers receive EntityNotFoundException (404) so that the existence of
     * someone else's private document is not revealed.
     */
    private void checkDocumentVisible(Document document, User user) {
        if (!Document.VISIBILITY_PRIVATE.equals(document.getVisibility())) {
            return;
        }
        Long userId = user != null ? user.getId() : null;
        Role role = user != null ? user.getRole() : null;
        Long ownerId = document.getOwner() != null ? document.getOwner().getId() : null;
        if (!canSeePrivate(ownerId, role, userId)) {
            throw new EntityNotFoundException("Document not found with id: " + document.getId());
        }
    }

    /**
     * Enforce the project-level visibility gate for an operation addressed by
     * project id (where the project entity is not loaded yet). Public projects
     * pass for everyone; private projects only for their owner or an ADMIN (404
     * otherwise — existence not revealed). When the project does not exist the
     * check is a no-op: the surrounding code keeps its legacy behaviour for that
     * case (e.g. empty list), and in the API flow the controller resolves the
     * project first, so a missing id can never reach here from a client request.
     */
    private void checkProjectVisibleById(Long projectId, User user) {
        projectRepository.findById(projectId)
                .ifPresent(p -> checkProjectVisibleForCreate(p, user));
    }

    /**
     * Enforce the project-level visibility gate for an already-loaded project.
     * Public projects pass for everyone; private projects only for their owner
     * or an ADMIN (404 otherwise — existence not revealed). A null project
     * (unit-test fixtures without a parent) passes — it is treated like legacy
     * public data.
     */
    private void checkProjectVisibleForCreate(Project project, User user) {
        if (project == null || !Project.VISIBILITY_PRIVATE.equals(project.getVisibility())) {
            return;
        }
        Long userId = user != null ? user.getId() : null;
        Role role = user != null ? user.getRole() : null;
        Long ownerId = project.getOwner() != null ? project.getOwner().getId() : null;
        if (!canSeePrivate(ownerId, role, userId)) {
            throw new EntityNotFoundException("Project not found with id: " + project.getId());
        }
    }

    /**
     * Validate the visibility value (null/blank = keep default, otherwise it
     * must be 'public' or 'private', case-insensitive).
     */
    private void validateVisibility(String visibility) {
        if (visibility == null || visibility.isBlank()) {
            return;
        }
        if (!Document.VISIBILITY_PUBLIC.equalsIgnoreCase(visibility.trim())
                && !Document.VISIBILITY_PRIVATE.equalsIgnoreCase(visibility.trim())) {
            throw new BadRequestException(
                    "Invalid visibility '" + visibility + "'. Allowed values: 'public', 'private'");
        }
    }

    /**
     * Normalize the visibility value to lowercase; null/blank defaults to 'public'.
     */
    private String normalizeVisibility(String visibility) {
        return (visibility == null || visibility.isBlank())
                ? Document.VISIBILITY_PUBLIC
                : visibility.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Whether the given user may see this document in a list/search result:
     * public documents always; private documents only for owner/ADMIN.
     */
    private boolean canSeeDocument(Document document, User user) {
        if (!Document.VISIBILITY_PRIVATE.equals(document.getVisibility())) {
            return true;
        }
        Long userId = user != null ? user.getId() : null;
        Role role = user != null ? user.getRole() : null;
        Long ownerId = document.getOwner() != null ? document.getOwner().getId() : null;
        return canSeePrivate(ownerId, role, userId);
    }

    // ==================== READ OPERATIONS (require READ permission) ====================

    /**
     * Get all documents in a project. Visibility-aware (WIKI4AI-99): a foreign
     * private project is 404; inside a visible project, other users' private
     * documents are absent from the list.
     */
    public List<DocumentDTO> getDocumentsByProject(Long projectId, String username) {
        User user = resolveUser(username);
        checkProjectVisibleById(projectId, user);
        permissionService.checkPermission(username, projectId, Permission.READ);
        return documentRepository.findByProjectId(projectId)
                .stream()
                .filter(d -> canSeeDocument(d, user))
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    /**
     * Get paginated documents in a project, ordered by update date (newest first).
     * Returns DocumentSummaryDTO (without content field) to keep list responses lightweight.
     * Visibility-aware (WIKI4AI-99): a foreign private project is 404; other users'
     * private documents are absent from the page.
     * <p>
     * WIKI4AI-184: this is now the no-parameter form of
     * {@link #getDocumentsByProjectPaginated(Long, int, int, String, String, String)} —
     * same default order (updatedAt DESC), plus pinned documents floated to the top.
     */
    public Page<DocumentSummaryDTO> getDocumentsByProjectPaginated(Long projectId, Pageable pageable, String username) {
        return getDocumentsByProjectPaginated(projectId, pageable.getPageNumber(), pageable.getPageSize(),
                null, null, username);
    }

    /**
     * List the documents of one project with the WIKI4AI-184 sort and filter parameters.
     *
     * <p>Unlike the project list, this one is paginated, so the ordering has to be
     * produced by the database: a Java-side sort of one page would sort each page on its
     * own and shuffle rows between pages. The key is therefore handed to the query, whose
     * ORDER BY starts with {@code pinned DESC} and ends with {@code id ASC} — without a
     * total order, {@code sort=manual} is not stable across pages, which is exactly what
     * the story requires.</p>
     *
     * <p>The Pageable is left unsorted on purpose. Spring Data appends a Pageable's Sort
     * <em>after</em> an existing ORDER BY, and the derived
     * {@code ...OrderByUpdatedAtDesc} methods put their own key <em>before</em> the
     * caller's; either way the requested order would be silently demoted.</p>
     *
     * @param projectId the project whose documents are listed
     * @param page      0-indexed page number (negative values clamp to 0)
     * @param pageSize  page size (clamped to at least 1 by the caller)
     * @param sort      one of {@link ListSort#ALLOWED}; null/blank = {@code updated_desc}
     * @param q         case-insensitive substring of title or content; null/blank = no filter
     * @param username  the authenticated caller
     * @return a page of matching documents in the requested order
     * @throws BadRequestException on an unknown sort key
     */
    public Page<DocumentSummaryDTO> getDocumentsByProjectPaginated(Long projectId, int page, int pageSize,
                                                                   String sort, String q, String username) {
        String sortKey = ListSort.normalize(sort, ListSort.DEFAULT_DOCUMENT_SORT, "sort");
        // "" rather than null: the query tests ":q = ''" so that the parameter type is
        // inferable and no null-comparison branch is needed in JPQL.
        String needle = (q == null || q.isBlank()) ? "" : q.trim();

        User user = resolveUser(username);
        checkProjectVisibleById(projectId, user);
        permissionService.checkPermission(username, projectId, Permission.READ);

        Pageable pageable = PageRequest.of(Math.max(page, 0), Math.max(pageSize, 1));
        // ADMIN sees every document in the project; everyone else only public ones
        // plus their own private ones (SQL-level filter keeps page totals correct).
        boolean seesAll = effectiveAdmin.mayActAsAdmin(user);
        Page<Document> result = seesAll
                ? documentRepository.findAllByProjectIdFiltered(projectId, needle, sortKey, pageable)
                : documentRepository.findVisibleByProjectIdFiltered(
                        projectId, user != null ? user.getId() : null, needle, sortKey, pageable);
        return result.map(this::convertToSummaryDTO);
    }

    /**
     * Get a single document by ID. Visibility-aware (WIKI4AI-99): a foreign
     * private project or a foreign private document is 404 (existence not revealed).
     */
    public DocumentDTO getDocumentById(Long id, String username) {
        User user = resolveUser(username);
        Document document = documentRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Document not found with id: " + id));
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);
        permissionService.checkPermission(username, document.getProject().getId(), Permission.READ);
        return convertToDTO(document);
    }

    /**
     * Get a single document by slug within a specific project. Visibility-aware
     * (WIKI4AI-99): a foreign private project or a foreign private document is 404.
     */
    public DocumentDTO getDocument(Long projectId, String slug, String username) {
        User user = resolveUser(username);
        permissionService.checkPermission(username, projectId, Permission.READ);
        Document document = documentRepository.findBySlugAndProjectId(slug, projectId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Document not found with slug '" + slug + "' in project " + projectId));
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);
        return convertToDTO(document);
    }

    // ==================== PIN + MANUAL ORDER (WIKI4AI-184) ====================
    //
    // The permission rule is updateDocumentBySlug's, unchanged: the project AND the
    // document must be visible to the caller (the visibility gate runs before the
    // permission check so a 403 can never reveal someone else's private document), and
    // the caller must hold UPDATE on the project. Pin and reorder change no content, so
    // UPDATE — the level move and copy already use — is the right level.
    //
    // Every write here is a JPQL UPDATE, and on this entity that is not a style choice:
    // @Version (WIKI4AI-72) makes a load-and-save bump the version, which would turn
    // another user's in-flight content edit into a 409 Conflict over a sidebar drag.
    // Hibernate does not apply @Version to bulk JPQL UPDATEs, so pinning and reordering
    // leave both version and updated_at exactly as they were.

    /**
     * Resolve a document for a pin/reorder write, applying the WIKI4AI-99 visibility
     * gates and the UPDATE permission check.
     */
    private Document requireDocumentForOrdering(Long projectId, String docSlug, String username) {
        User user = resolveUser(username);
        Document document = documentRepository.findBySlugAndProjectId(docSlug, projectId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Document not found with slug '" + docSlug + "' in project " + projectId));
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);
        permissionService.checkPermission(username, projectId, Permission.UPDATE);
        return document;
    }

    /**
     * Re-read a document after a JPQL UPDATE cleared the persistence context; the
     * previously loaded instance is detached and still carries the old pinned/sortOrder.
     */
    private Document reloadDocument(Long id) {
        return documentRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Document not found with id: " + id));
    }

    /**
     * Pin a document to the top of its project's list (WIKI4AI-184). On the first pin it
     * also takes the manual position above the current first document, so it lands at the
     * top of a {@code sort=manual} list. Re-pinning keeps the position.
     *
     * <p>The optimistic-locking {@code version} of the document is NOT changed — see the
     * section comment.</p>
     *
     * @param projectId the project the document belongs to
     * @param docSlug   the document slug
     * @param username  the authenticated caller
     * @return the updated document
     */
    @Transactional
    public DocumentDTO pinDocument(Long projectId, String docSlug, String username) {
        // WIKI4AI-197 commit 11: the lock is taken BEFORE anything is read. A Document that
        // is already in the persistence context keeps the values it was loaded with — the
        // locking query returns the managed instance rather than refreshing it — so a row
        // read before the lock can carry a sortOrder that was never the current one.
        // projectId is a parameter, so the mutex is available before the lookup.
        lockProjectList(projectId);
        Document document = requireDocumentForOrdering(projectId, docSlug, username);
        int order = document.isPinned()
                ? document.getSortOrder()
                : documentRepository.minSortOrderForProject(projectId) - 1;
        documentRepository.updatePinning(document.getId(), true, order);
        return convertToDTO(reloadDocument(document.getId()));
    }

    /**
     * Unpin a document (WIKI4AI-184). {@code sort_order} is kept, so the document returns
     * to the place it held before it was pinned. The {@code version} is not changed.
     *
     * @param projectId the project the document belongs to
     * @param docSlug   the document slug
     * @param username  the authenticated caller
     * @return the updated document
     */
    @Transactional
    public DocumentDTO unpinDocument(Long projectId, String docSlug, String username) {
        // WIKI4AI-197 commit 11: lock first, then read (see pinDocument for why). Unpin
        // writes sort_order too — it keeps the value — so it is a writer like any other.
        lockProjectList(projectId);
        Document document = requireDocumentForOrdering(projectId, docSlug, username);
        documentRepository.updatePinning(document.getId(), false, document.getSortOrder());
        return convertToDTO(reloadDocument(document.getId()));
    }

    /**
     * Move a document inside its project's manual order (WIKI4AI-184).
     *
     * <p>The renumbering covers every document of the project — including private ones
     * the caller cannot see — because {@code sort_order} is compared inside the project
     * and renumbering only the visible subset would leave the invisible rows holding
     * colliding positions.</p>
     *
     * @param projectId the project the document belongs to
     * @param docSlug   the document to move
     * @param request   exactly one of beforeSlug / afterSlug / position
     * @param username  the authenticated caller
     * @return the moved document, with its new position
     * @throws BadRequestException     when the body is not exactly one selector
     * @throws EntityNotFoundException when the anchor slug does not exist in this project
     */
    @Transactional
    public DocumentDTO reorderDocument(Long projectId, String docSlug,
                                       ReorderRequestDTO request, String username) {
        // WIKI4AI-197 commit 11. The lock comes BEFORE every read in this method, including
        // the lookup of the moved document. The lock is the parent project row, not the N
        // document rows — one row is one mutex, and N locked rows would let two drags that
        // locked in different orders deadlock.
        lockProjectList(projectId);
        Document document = requireDocumentForOrdering(projectId, docSlug, username);
        List<Document> ordered = documentRepository.findByProjectId(projectId).stream()
                .sorted(ListSort.manualDocumentOrder())
                .collect(Collectors.toList());

        int target = documentTargetIndex(ordered, document, request);
        ordered.remove(document);
        ordered.add(target, document);

        for (int i = 0; i < ordered.size(); i++) {
            Document row = ordered.get(i);
            if (row.getSortOrder() != i) {
                // Compare-and-set, not load-and-save: the write is refused if the row moved
                // since the read. Under the project lock that cannot happen; if a future
                // writer skips the lock it fails here instead of corrupting the order.
                int moved = documentRepository.updateSortOrderIfCurrent(
                        row.getId(), i, row.getSortOrder());
                if (moved == 0) {
                    throw new OptimisticLockException(
                            "Document ordering changed concurrently; retry the reorder");
                }
            }
        }
        return convertToDTO(reloadDocument(document.getId()));
    }

    /**
     * Take the mutex that serialises every writer of one project's manual order
     * (WIKI4AI-197 commit 11). {@code sort_order} is scoped to the project, so the project
     * row is the natural unit: one locked row, no deadlock between two drags in the same
     * project, and every writer (pin, unpin, reorder, create, upload, copy) queues behind
     * the others.
     *
     * <p>Must be called inside a transaction and before the list or the min is read.</p>
     *
     * <p>The result is deliberately ignored. Every caller has already resolved the project
     * (or a document that belongs to it), so a missing project here would fail one line
     * later anyway; refusing to lock would add a 404 whose message is less accurate than
     * the one the caller produces.</p>
     *
     * @param projectId the project whose manual order is about to change
     */
    private void lockProjectList(Long projectId) {
        projectRepository.findProjectByIdForUpdate(projectId);
    }

    /**
     * Resolve the requested slot to an index in the list <b>without</b> the moved
     * document. See {@code ProjectService.projectTargetIndex} for why the anchor needs no
     * off-by-one correction once the item has been lifted out of the list.
     */
    private int documentTargetIndex(List<Document> ordered, Document moved, ReorderRequestDTO request) {
        if (request == null) {
            throw new BadRequestException(
                    "Reorder requires exactly one of: beforeSlug, afterSlug, position");
        }
        int selectors = (request.getBeforeSlug() == null ? 0 : 1)
                + (request.getAfterSlug() == null ? 0 : 1)
                + (request.getPosition() == null ? 0 : 1);
        if (selectors != 1) {
            throw new BadRequestException(
                    "Reorder requires exactly one of: beforeSlug, afterSlug, position (got "
                            + selectors + ")");
        }

        // "Move X before X" is a no-op, not a 404.
        if (moved.getSlug().equals(request.getBeforeSlug())
                || moved.getSlug().equals(request.getAfterSlug())) {
            return indexOfDocumentSlug(ordered, moved.getSlug());
        }

        List<Document> without = new ArrayList<>(ordered);
        without.remove(moved);

        if (request.getPosition() != null) {
            return Math.max(0, Math.min(request.getPosition(), without.size()));
        }
        if (request.getBeforeSlug() != null) {
            return indexOfDocumentSlug(without, request.getBeforeSlug());
        }
        return indexOfDocumentSlug(without, request.getAfterSlug()) + 1;
    }

    /** Index of a slug in a document list; 404 when it is not there. */
    private int indexOfDocumentSlug(List<Document> list, String slug) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).getSlug().equals(slug)) {
                return i;
            }
        }
        throw new EntityNotFoundException("Document not found with slug: " + slug);
    }

    // ==================== CREATE OPERATIONS (require CREATE permission) ====================

    /**
     * Create a new document in a project.
     */
    @Transactional
    public DocumentDTO createDocument(Long projectId, DocumentCreateDTO dto, String username) {
        User user = resolveUser(username);

        // Validate that the project exists and is visible to the caller (WIKI4AI-99:
        // a foreign private project is 404 before anything else is revealed).
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new EntityNotFoundException("Project not found with id: " + projectId));
        checkProjectVisibleForCreate(project, user);

        permissionService.checkPermission(username, projectId, Permission.CREATE);

        // Validate title uniqueness within project
        if (documentRepository.findByProjectIdAndTitle(projectId, dto.getTitle()).isPresent()) {
            throw new IllegalArgumentException(
                    "A document with this title already exists in the project");
        }

        // WIKI4AI-99: visibility is optional (default 'public'); the owner is always
        // the authenticated creator and never comes from the client.
        validateVisibility(dto.getVisibility());

        // WIKI4AI-234: the secret guard runs BEFORE the document is stored. Internal
        // writes (first-run seeder, migration import) pass a null username and are
        // deliberately not guarded, so no existing internal flow can start failing.
        guardDocumentWrite("dokument", dto.getTitle(), dto.getContent(), null, username,
                dto.getAllowSecretFindings());

        Document document = new Document();
        document.setTitle(dto.getTitle());
        document.setContent(dto.getContent());
        document.setProject(project);
        document.setVisibility(normalizeVisibility(dto.getVisibility()));
        if (user != null) {
            document.setOwner(user);
        }
        // WIKI4AI-134: attribution is additive — owner_id stays the ownership
        // column, the actor columns only record who actually performed the
        // write. Null (a caller carrying no actor) is the normal case.
        document.setCreatedByActorId(requestActorResolver.currentAttributionActorId(username));

        // WIKI4AI-184: a new document takes the slot above the current first one of its
        // project, so a sort=manual list shows it where updated_desc has always shown it.
        // WIKI4AI-197 commit 11: min-1 is read under the project's ordering lock, or two
        // concurrent creates both take the same slot above it.
        lockProjectList(projectId);
        document.setSortOrder(documentRepository.minSortOrderForProject(projectId) - 1);

        Document saved = documentRepository.save(document);
        embeddingQueueService.enqueueFor(saved); // WIKI4AI-197 c17: queued, embedded after commit
        return convertToDTO(saved);
    }

    /**
     * Upload a markdown file and create a document from it.
     */
    @Transactional
    public DocumentDTO uploadDocument(Long projectId, String filename, String content, String username) {
        User user = resolveUser(username);

        // Validate that the project exists and is visible to the caller (WIKI4AI-99).
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new EntityNotFoundException("Project not found with id: " + projectId));
        checkProjectVisibleForCreate(project, user);

        permissionService.checkPermission(username, projectId, Permission.CREATE);

        // Extract title from filename (remove .md or .markdown extension)
        String title = extractTitleFromFilename(filename);

        // Validate title uniqueness within project
        if (documentRepository.findByProjectIdAndTitle(projectId, title).isPresent()) {
            throw new IllegalArgumentException(
                    "A document with this title already exists in the project");
        }

        // WIKI4AI-99: uploads are public by default; the owner is always the
        // authenticated uploader (never from client input).
        Document document = new Document();
        document.setTitle(title);
        document.setContent(content);
        document.setProject(project);
        document.setVisibility(Document.VISIBILITY_PUBLIC);
        if (user != null) {
            document.setOwner(user);
        }
        // WIKI4AI-134: an upload is a create — attributed to the uploading actor.
        document.setCreatedByActorId(requestActorResolver.currentAttributionActorId(username));

        // WIKI4AI-184: a new document takes the slot above the current first one of its
        // project, so a sort=manual list shows it where updated_desc has always shown it.
        // WIKI4AI-197 commit 11: min-1 is read under the project's ordering lock, or two
        // concurrent creates both take the same slot above it.
        lockProjectList(projectId);
        document.setSortOrder(documentRepository.minSortOrderForProject(projectId) - 1);

        Document saved = documentRepository.save(document);
        embeddingQueueService.enqueueFor(saved); // WIKI4AI-197 c17: queued, embedded after commit
        return convertToDTO(saved);
    }

    // ==================== UPDATE OPERATIONS (require UPDATE permission) ====================

    /**
     * Update an existing document by ID.
     * Partial update: only provided fields are applied, the rest stay unchanged.
     * At least one of title/content/contentEdits must be provided; a blank title
     * and a mix of content with contentEdits are rejected with 400.
     * When contentEdits are applied, the DTO is stamped with editsApplied.
     * WIKI4AI-72: when dto.expectedVersion is set and does not match the current
     * version, throws DocumentVersionConflictException (409) before any change;
     * the @Version column additionally guards truly concurrent commits.
     */
    @Transactional
    public DocumentDTO updateDocument(Long id, DocumentUpdateDTO dto, String username) {
        User user = resolveUser(username);
        Document document = documentRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Document not found with id: " + id));

        // WIKI4AI-99: a foreign private project or a foreign private document is 404
        // (existence not revealed); public records keep the existing UPDATE check.
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);

        permissionService.checkPermission(username, document.getProject().getId(), Permission.UPDATE);

        // WIKI4AI-234: scan the text the update would write (content, or the strings
        // an edit chain would introduce) BEFORE anything changes.
        guardDocumentWrite("dokument", dto.getTitle(), dto.getContent(), dto.getContentEdits(),
                username, dto.getAllowSecretFindings());

        checkExpectedVersion(dto, document);
        int editsApplied = applyUpdate(dto, document);

        // WIKI4AI-134: the update is stamped with the actor of THIS request, read
        // off the verified credential. A value sent in the body is not consulted
        // at all, so an agent cannot attribute its write to another actor.
        document.setUpdatedByActorId(requestActorResolver.currentAttributionActorId(username));

        Document saved = documentRepository.save(document);
        // WIKI4AI-72: fail fast — flush now so a concurrent commit surfaces as an
        // optimistic-locking failure (409) before the (slow) embedding call runs.
        documentRepository.flush();
        embeddingQueueService.enqueueFor(saved); // WIKI4AI-197 c17: queued, embedded after commit
        DocumentDTO result = convertToDTO(saved);
        if (editsApplied > 0) {
            result.setEditsApplied(editsApplied);
        }
        return result;
    }

    /**
     * Update an existing document by slug within a specific project.
     * Partial update: only provided fields are applied, the rest stay unchanged.
     * At least one of title/content/contentEdits must be provided; a blank title
     * and a mix of content with contentEdits are rejected with 400.
     * When contentEdits are applied, the DTO is stamped with editsApplied.
     * WIKI4AI-72: when dto.expectedVersion is set and does not match the current
     * version, throws DocumentVersionConflictException (409) before any change;
     * the @Version column additionally guards truly concurrent commits.
     */
    @Transactional
    public DocumentDTO updateDocumentBySlug(Long projectId, String slug, DocumentUpdateDTO dto, String username) {
        User user = resolveUser(username);
        Document document = documentRepository.findBySlugAndProjectId(slug, projectId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Document not found with slug '" + slug + "' in project " + projectId));

        // WIKI4AI-99: a foreign private project or a foreign private document is 404
        // (existence not revealed) — the visibility gate runs BEFORE the permission
        // check so that a 403 can never reveal the existence of someone else's
        // private record. Public records keep the existing UPDATE check (403).
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);

        permissionService.checkPermission(username, projectId, Permission.UPDATE);

        // WIKI4AI-234: same guard as updateDocument — this path is what the MCP
        // update_document tool and the WebUI take.
        guardDocumentWrite("dokument", dto.getTitle(), dto.getContent(), dto.getContentEdits(),
                username, dto.getAllowSecretFindings());

        checkExpectedVersion(dto, document);
        int editsApplied = applyUpdate(dto, document);

        // WIKI4AI-134: the update is stamped with the actor of THIS request, read
        // off the verified credential. A value sent in the body is not consulted
        // at all, so an agent cannot attribute its write to another actor.
        document.setUpdatedByActorId(requestActorResolver.currentAttributionActorId(username));

        Document saved = documentRepository.save(document);
        // WIKI4AI-72: fail fast — flush now so a concurrent commit surfaces as an
        // optimistic-locking failure (409) before the (slow) embedding call runs.
        documentRepository.flush();
        embeddingQueueService.enqueueFor(saved); // WIKI4AI-197 c17: queued, embedded after commit
        DocumentDTO result = convertToDTO(saved);
        if (editsApplied > 0) {
            result.setEditsApplied(editsApplied);
        }
        return result;
    }

    /**
     * WIKI4AI-234: the single document-side door of the secret guard. Scans the title
     * and the text the write would store — full content, or the strings an edit chain
     * would introduce (the {@code find} strings are deliberately NOT scanned: they
     * quote what is already stored, and refusing a cleanup edit for naming the secret
     * it removes would punish exactly the repair we want).
     */
    private void guardDocumentWrite(String channel, String title, String content,
                                    List<ContentEditDTO> edits, String username,
                                    Boolean allowSecretFindings) {
        List<SecretGuardService.Segment> segments = new ArrayList<>();
        if (title != null) {
            segments.add(new SecretGuardService.Segment("titulok", title));
        }
        if (content != null) {
            segments.add(new SecretGuardService.Segment("obsah", content));
        }
        if (edits != null) {
            for (ContentEditDTO edit : edits) {
                if (edit != null && edit.getReplace() != null) {
                    segments.add(new SecretGuardService.Segment("edit", edit.getReplace()));
                }
            }
        }
        secretGuardService.guard(channel, segments, username,
                Boolean.TRUE.equals(allowSecretFindings));
    }

    /**
     * WIKI4AI-72: enforce the caller's expectedVersion (optimistic locking).
     * When present and different from the document's current version, another
     * writer modified the document since the caller last read it — reject with
     * DocumentVersionConflictException (409) BEFORE applying any change.
     * A null expectedVersion keeps the legacy behavior (backward compatible);
     * concurrent writers are still caught by the JPA @Version safety net at
     * flush/commit time.
     */
    private void checkExpectedVersion(DocumentUpdateDTO dto, Document document) {
        Long expected = dto.getExpectedVersion();
        if (expected == null) {
            return;
        }
        Long current = document.getVersion() != null ? document.getVersion() : 0L;
        if (!expected.equals(current)) {
            throw new DocumentVersionConflictException(current, expected);
        }
    }

    /**
     * Apply a partial update to a document.
     * Fails fast (400) when no field is provided, when the title is blank, or
     * when both content and contentEdits are sent (mutual exclusivity).
     * Setting a non-null title regenerates the slug; null fields are left untouched.
     * WIKI4AI-99: a non-null visibility ('public'/'private') changes the document's
     * visibility; null leaves it unchanged (a visibility-only update is valid).
     *
     * @return the number of contentEdits applied (0 for title-only / content-only updates)
     */
    private int applyUpdate(DocumentUpdateDTO dto, Document document) {
        boolean hasEdits = dto.getContentEdits() != null && !dto.getContentEdits().isEmpty();
        boolean hasVisibility = dto.getVisibility() != null && !dto.getVisibility().isBlank();
        if (dto.getContent() != null && hasEdits) {
            throw new BadRequestException(
                    "Cannot combine 'content' (full replace) with 'contentEdits' (incremental edits) in the same request");
        }
        if (dto.getTitle() == null && dto.getContent() == null && !hasEdits && !hasVisibility) {
            throw new BadRequestException(
                    "At least one of title, content, contentEdits or visibility must be provided");
        }
        if (dto.getTitle() != null && dto.getTitle().isBlank()) {
            throw new BadRequestException("Title must not be blank");
        }

        int editsApplied = 0;
        if (hasEdits) {
            String current = document.getContent() != null ? document.getContent() : "";
            document.setContent(applyContentEdits(current, dto.getContentEdits()));
            editsApplied = dto.getContentEdits().size();
        } else if (dto.getContent() != null) {
            document.setContent(dto.getContent());
        }
        if (dto.getTitle() != null) {
            document.setTitle(dto.getTitle());
        }
        if (hasVisibility) {
            validateVisibility(dto.getVisibility());
            document.setVisibility(normalizeVisibility(dto.getVisibility()));
        }
        return editsApplied;
    }

    /**
     * Apply a list of find/replace edits to the current content, sequentially —
     * each edit sees the result of the previous one (supports chained changes).
     *
     * Rules:
     * - find is matched EXACTLY (case-sensitive, including whitespace)
     * - 0 occurrences -> ContentEditException(editIndex, occurrences=0)
     * - >1 occurrence without replaceAll -> ContentEditException(editIndex, occurrences)
     * - replaceAll=true replaces all occurrences; replace:"" deletes the text
     *
     * Pure function, unit-testable without a database.
     */
    public static String applyContentEdits(String current, List<ContentEditDTO> edits) {
        if (edits == null || edits.isEmpty()) {
            throw new BadRequestException("contentEdits must not be empty");
        }
        String result = current != null ? current : "";
        for (int i = 0; i < edits.size(); i++) {
            ContentEditDTO edit = edits.get(i);
            if (edit == null || edit.getFind() == null || edit.getFind().isBlank()) {
                throw new ContentEditException(
                        "Edit at index " + i + " has a blank 'find'; it must match existing text exactly", i, 0);
            }
            if (edit.getReplace() == null) {
                throw new ContentEditException(
                        "Edit at index " + i + " has a null 'replace'; use an empty string to delete the matched text",
                        i, 0);
            }
            String find = edit.getFind();
            int occurrences = countOccurrences(result, find);
            if (occurrences == 0) {
                throw new ContentEditException("find not found", i, 0);
            }
            boolean replaceAll = edit.getReplaceAll() != null && edit.getReplaceAll();
            if (occurrences > 1 && !replaceAll) {
                throw new ContentEditException(
                        "Edit at index " + i + " matched " + occurrences
                                + " occurrences; set replaceAll=true to replace all of them",
                        i, occurrences);
            }
            result = result.replace(find, edit.getReplace());
        }
        return result;
    }

    /**
     * Count non-overlapping occurrences of needle in haystack.
     */
    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int index = 0;
        while ((index = haystack.indexOf(needle, index)) != -1) {
            count++;
            index += needle.length();
        }
        return count;
    }

    // ==================== DELETE OPERATIONS (require DELETE permission) ====================

    /**
     * Detach a document from its parent collection before deleting it.
     *
     * <p>{@code Project.documents} is mapped with {@code cascade = CascadeType.ALL,
     * orphanRemoval = true}. When the collection has already been initialized in this session —
     * which always happens in the API flow, because project DTO conversion touches
     * {@code getDocuments()} before the delete runs — a plain {@code em.remove(document)} leaves
     * the document inside the in-memory bag. The flush-time PERSIST_ON_FLUSH cascade then walks
     * the bag, finds the just-deleted element (its EntityEntry still exists with status DELETED)
     * and calls {@code ActionQueue.unScheduleDeletion()}, silently cancelling the pending delete:
     * no DELETE SQL is issued, the row survives the commit, yet the API returns 204.</p>
     *
     * <p>Removing the element from the collection first keeps it invisible to the flush-time
     * cascade, so the scheduled deletion actually executes. See
     * {@code DocumentDeleteUnscheduleRegressionTest}.</p>
     */
    private void detachFromParentCollection(Document document) {
        Project project = document.getProject();
        if (project != null && project.getDocuments() != null) {
            project.getDocuments().remove(document);
        }
    }

    /**
     * Delete a document by ID.
     */
    @Transactional
    public void deleteDocument(Long id, String username) {
        User user = resolveUser(username);
        Document document = documentRepository.findById(id)
                .orElseThrow(() -> new EntityNotFoundException("Document not found with id: " + id));

        // WIKI4AI-99: a foreign private project or a foreign private document is 404
        // (existence not revealed). Anonymous callers (test mode) only reach public
        // records here — the same visibility gate applies to them.
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);

        if (user != null) {
            permissionService.checkPermission(username, document.getProject().getId(), Permission.DELETE);
        }
        detachFromParentCollection(document);
        documentRepository.delete(document);
    }

    /**
     * Delete a document by slug within a specific project.
     */
    @Transactional
    public void deleteDocumentBySlug(Long projectId, String slug, String username) {
        User user = resolveUser(username);
        Document document = documentRepository.findBySlugAndProjectId(slug, projectId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Document not found with slug '" + slug + "' in project " + projectId));

        // WIKI4AI-99: a foreign private project or a foreign private document is 404
        // (existence not revealed) — before the permission check, so that a 403 can
        // never reveal the existence of someone else's private record.
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);

        if (user != null) {
            permissionService.checkPermission(username, projectId, Permission.DELETE);
        }
        detachFromParentCollection(document);
        documentRepository.delete(document);
        documentRepository.flush(); // Ensure deletion is persisted immediately
    }

    // ==================== LINK OPERATIONS (require UPDATE permission) ====================

    /**
     * Add a link between two documents.
     */
    @Transactional
    public DocumentDTO addLink(Long sourceDocId, Long targetDocId, String username) {
        User user = resolveUser(username);

        // Validate documents exist
        Document source = documentRepository.findById(sourceDocId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Source document not found with id: " + sourceDocId));

        Document target = documentRepository.findById(targetDocId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Target document not found with id: " + targetDocId));

        // WIKI4AI-99: a foreign private project/document is 404 (existence not revealed)
        // — before the permission check, so that a 403 never reveals existence.
        checkProjectVisibleForCreate(source.getProject(), user);
        checkDocumentVisible(source, user);
        checkDocumentVisible(target, user);

        // Check permission on the project
        permissionService.checkPermission(username, source.getProject().getId(), Permission.UPDATE);

        // Prevent self-linking
        if (sourceDocId.equals(targetDocId)) {
            throw new IllegalArgumentException("Cannot link a document to itself");
        }

        // Validate both documents belong to the same project
        Long sourceProjectId = source.getProject().getId();
        Long targetProjectId = target.getProject().getId();
        if (!sourceProjectId.equals(targetProjectId)) {
            throw new IllegalArgumentException(
                    "Documents must belong to the same project. Source project: " + sourceProjectId
                            + ", Target project: " + targetProjectId);
        }

        // Prevent duplicate links
        if (source.getLinkedDocuments().contains(target)) {
            throw new IllegalArgumentException("Link already exists between these documents");
        }

        source.addLinkedDocument(target);
        // WIKI4AI-134: linking changes the source document — attributed to this caller.
        source.setUpdatedByActorId(requestActorResolver.currentAttributionActorId(username));
        Document saved = documentRepository.save(source);
        return convertToDTO(saved);
    }

    /**
     * Remove a link between two documents.
     */
    @Transactional
    public void removeLink(Long sourceDocId, Long targetDocId, String username) {
        User user = resolveUser(username);

        Document source = documentRepository.findById(sourceDocId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Source document not found with id: " + sourceDocId));

        Document target = documentRepository.findById(targetDocId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Target document not found with id: " + targetDocId));

        // WIKI4AI-99: a foreign private project/document is 404 (existence not revealed)
        // — before the permission check, so that a 403 never reveals existence.
        checkProjectVisibleForCreate(source.getProject(), user);
        checkDocumentVisible(source, user);
        checkDocumentVisible(target, user);

        permissionService.checkPermission(username, source.getProject().getId(), Permission.UPDATE);

        if (!source.getLinkedDocuments().contains(target)) {
            throw new IllegalArgumentException("Link does not exist between these documents");
        }

        source.removeLinkedDocument(target);
        // WIKI4AI-134: removing a link changes the source document too.
        source.setUpdatedByActorId(requestActorResolver.currentAttributionActorId(username));
        documentRepository.save(source);
    }

    // ==================== LINK READ OPERATIONS (require READ permission) ====================

    /**
     * Get all documents linked from a specific document. Visibility-aware
     * (WIKI4AI-99): the source must be visible; other users' private linked
     * documents are absent from the result.
     */
    public List<DocumentDTO> getLinkedDocuments(Long docId, String username) {
        User user = resolveUser(username);
        Document document = documentRepository.findById(docId)
                .orElseThrow(() -> new EntityNotFoundException("Document not found with id: " + docId));
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);
        permissionService.checkPermission(username, document.getProject().getId(), Permission.READ);

        return document.getLinkedDocuments()
                .stream()
                .filter(d -> canSeeDocument(d, user))
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    /**
     * Get all documents that link TO a specific document (backlinks/reverse links).
     * Visibility-aware (WIKI4AI-99): the source must be visible; other users'
     * private backlinkers are absent from the result.
     */
    public List<DocumentDTO> getBacklinks(Long docId, String username) {
        User user = resolveUser(username);
        Document document = documentRepository.findById(docId)
                .orElseThrow(() -> new EntityNotFoundException("Document not found with id: " + docId));
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);
        permissionService.checkPermission(username, document.getProject().getId(), Permission.READ);

        return documentRepository.findByLinkedDocumentsId(docId)
                .stream()
                .filter(d -> canSeeDocument(d, user))
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    // ==================== CONTENT & SEARCH (require READ permission) ====================

    /**
     * Get document content with rendered HTML, extracted wiki links, and linked documents.
     * Visibility-aware (WIKI4AI-99): a foreign private project or a foreign private
     * document is 404 (existence not revealed).
     */
    public DocumentContentDTO getDocumentContent(Long projectId, String slug, String username) {
        User user = resolveUser(username);
        permissionService.checkPermission(username, projectId, Permission.READ);
        Document document = documentRepository.findBySlugAndProjectId(slug, projectId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Document not found with slug '" + slug + "' in project " + projectId));
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);

        // Extract wiki links from raw content
        List<String> wikiLinks = markdownService.extractWikiLinks(document.getContent());

        // Build a map of document titles to slugs for wiki link URL resolution
        Map<String, String> titleToSlug = documentRepository.findByProjectId(projectId).stream()
                .collect(Collectors.toMap(
                        d -> d.getTitle().toLowerCase(),
                        Document::getSlug,
                        (existing, replacement) -> existing
                ));

        // Render markdown with wiki links replaced by proper anchor tags
        String htmlContent = markdownService.renderWithWikiLinks(document.getContent(), "", titleToSlug);

        // Get linked documents as DTOs
        List<DocumentDTO> linkedDocuments = document.getLinkedDocuments().stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());

        return new DocumentContentDTO(
                document.getId(),
                document.getTitle(),
                htmlContent,
                wikiLinks,
                linkedDocuments
        );
    }

    /**
     * Hybrid document search within a project (WIKI4AI-35, epic WIKI4AI-26).
     *
     * <p>Combines the existing text LIKE path with pgvector cosine similarity
     * (top {@value VECTOR_TOP_N}) and fuses both rankings with Reciprocal Rank
     * Fusion. Documents are returned in descending fused score order, each DTO
     * stamped with its score.</p>
     *
     * <p><b>Graceful degradation:</b> when the embedding sidecar is unavailable
     * (or fails mid-request) only the text path runs — search never 500s
     * because of embeddings. Documents without an embedding are simply absent
     * from the vector ranking.</p>
     *
     * <p><b>Similarity threshold (WIKI4AI-90):</b> vector hits below
     * {@code wiki4ai.search.semantic-min-similarity} (default 0.35) are dropped
     * from the vector ranking before fusion — see {@link #applySemanticThreshold}.
     * The text path is unaffected; a query whose vector hits all fall below the
     * threshold degrades to text-only results.</p>
     */
    public List<DocumentDTO> searchDocuments(Long projectId, String keyword, String username) {
        User user = resolveUser(username);

        // WIKI4AI-99: a foreign private project is 404 (existence not revealed).
        checkProjectVisibleById(projectId, user);

        permissionService.checkPermission(username, projectId, Permission.READ);

        // 1) Text path (existing behaviour, always runs).
        List<Document> textResults = documentRepository.findByProjectIdAndContentContaining(projectId, keyword);

        Map<Long, Document> byId = new LinkedHashMap<>();
        for (Document d : textResults) {
            byId.put(d.getId(), d);
        }

        // 2) Vector path (only when the sidecar is reachable).
        List<Object[]> vectorHits = List.of();
        if (embeddingService.getClient().isAvailable()) {
            try {
                float[] queryVector = embeddingService.getClient().embedQuery(keyword.trim());
                String literal = EmbeddingClient.toVectorLiteral(queryVector);
                vectorHits = applySemanticThreshold(
                        documentRepository.findTopByEmbeddingSimilarity(projectId, literal, VECTOR_TOP_N));
                for (Object[] hit : vectorHits) {
                    Long id = (Long) hit[0];
                    if (!byId.containsKey(id)) {
                        documentRepository.findById(id).ifPresent(d -> byId.put(id, d));
                    }
                }
            } catch (Exception e) {
                // Sidecar died between the probe and the call — fall back to text only.
                log.warn("Vector search unavailable for project {}: {}", projectId, e.getMessage());
                vectorHits = List.of();
            }
        }

        // 3) Reciprocal Rank Fusion over both rankings (k = RRF_K) — shared helper,
        //    identical math to the global path (WIKI4AI-61).
        Map<Long, Double> scores = fuseRrfScores(textResults, vectorHits);

        return scores.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .map(e -> {
                    Document d = byId.get(e.getKey());
                    if (d == null) {
                        return null; // deleted between query and mapping — skip
                    }
                    // WIKI4AI-99: other users' private documents are absent from results.
                    if (!canSeeDocument(d, user)) {
                        return null;
                    }
                    DocumentDTO dto = convertToDTO(d);
                    dto.setScore(Math.round(e.getValue() * 1_000_000.0) / 1_000_000.0);
                    return dto;
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    /**
     * Global (cross-project) hybrid document search (WIKI4AI-61).
     *
     * <p>Same hybrid semantics as {@link #searchDocuments} — text LIKE path always,
     * pgvector cosine top-N when the embedding sidecar is available, fused with
     * Reciprocal Rank Fusion via the shared {@link #fuseRrfScores} helper — but without
     * any project filter. Access control is enforced at the security layer: the
     * endpoint requires a valid JWT (login-only policy) and wiki convention grants
     * READ on all projects to every authenticated user, so no per-project check runs
     * here.</p>
     *
     * <p><b>Graceful degradation:</b> when the embedding sidecar is unavailable (or
     * fails mid-request) only the text path runs — search never 500s because of
     * embeddings. Documents without an embedding are simply absent from the vector
     * ranking.</p>
     *
     * <p><b>Similarity threshold (WIKI4AI-90):</b> vector hits below
     * {@code wiki4ai.search.semantic-min-similarity} (default 0.35) are dropped
     * from the vector ranking before fusion — see {@link #applySemanticThreshold}.
     * The text path is unaffected; a query whose vector hits all fall below the
     * threshold degrades to text-only results, making the empty state reachable.</p>
     *
     * @param keyword  search keyword (already validated as non-blank by the controller)
     * @param username authenticated user name — WIKI4AI-99: used for the visibility
     *                 filter (private documents and documents inside private projects
     *                 are only visible to their owner and ADMIN users)
     * @param limit    maximum number of results to return (clamped by the controller)
     */
    public List<GlobalSearchResultDTO> searchDocumentsGlobal(String keyword, String username, int limit) {
        User user = resolveUser(username);

        // 1) Text path (always runs), across all projects.
        List<Document> textResults = documentRepository.findByContentContaining(keyword);

        Map<Long, Document> byId = new LinkedHashMap<>();
        for (Document d : textResults) {
            byId.put(d.getId(), d);
        }

        // 2) Vector path (only when the sidecar is reachable), across all projects.
        List<Object[]> vectorHits = List.of();
        if (embeddingService.getClient().isAvailable()) {
            try {
                float[] queryVector = embeddingService.getClient().embedQuery(keyword.trim());
                String literal = EmbeddingClient.toVectorLiteral(queryVector);
                vectorHits = applySemanticThreshold(
                        documentRepository.findTopByEmbeddingSimilarityGlobal(literal, VECTOR_TOP_N));
                for (Object[] hit : vectorHits) {
                    Long id = (Long) hit[0];
                    if (!byId.containsKey(id)) {
                        documentRepository.findById(id).ifPresent(d -> byId.put(id, d));
                    }
                }
            } catch (Exception e) {
                // Sidecar died between the probe and the call — fall back to text only.
                log.warn("Vector search unavailable for global search: {}", e.getMessage());
                vectorHits = List.of();
            }
        }

        // 3) Reciprocal Rank Fusion over both rankings (k = RRF_K) — shared helper,
        //    identical math to the per-project path.
        Map<Long, Double> scores = fuseRrfScores(textResults, vectorHits);

        // 4) Project attribution: one batch fetch for all distinct projects in the hits.
        List<Long> projectIds = byId.values().stream()
                .map(d -> d.getProject().getId())
                .distinct()
                .collect(Collectors.toList());
        Map<Long, Project> projectsById = projectIds.isEmpty()
                ? Map.of()
                : projectRepository.findAllById(projectIds).stream()
                        .collect(Collectors.toMap(Project::getId, p -> p));

        // 5) Map to the lightweight global DTO (excerpt instead of full content), capped at limit.
        return scores.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .map(e -> {
                    Document d = byId.get(e.getKey());
                    if (d == null) {
                        return null; // deleted between query and mapping — skip
                    }
                    Project project = projectsById.get(d.getProject().getId());
                    // WIKI4AI-99: documents inside a private project are unreachable for
                    // non-owner/non-ADMIN callers, and so are private documents themselves.
                    if (project != null && Project.VISIBILITY_PRIVATE.equals(project.getVisibility())
                            && !canSeePrivate(
                                    project.getOwner() != null ? project.getOwner().getId() : null,
                                    user != null ? user.getRole() : null,
                                    user != null ? user.getId() : null)) {
                        return null;
                    }
                    if (!canSeeDocument(d, user)) {
                        return null;
                    }
                    return GlobalSearchResultDTO.builder()
                            .id(d.getId())
                            .title(d.getTitle())
                            .slug(d.getSlug())
                            .projectId(d.getProject().getId())
                            .projectSlug(project != null ? project.getSlug() : null)
                            .projectName(project != null ? project.getName() : null)
                            .score(Math.round(e.getValue() * 1_000_000.0) / 1_000_000.0)
                            .updatedAt(d.getUpdatedAt())
                            .excerpt(buildExcerpt(d.getContent(), keyword))
                            .build();
                })
                .filter(Objects::nonNull)
                .limit(limit)
                .collect(Collectors.toList());
    }

    /**
     * Reciprocal Rank Fusion over the text and vector rankings (k = {@value RRF_K}).
     *
     * <p>Shared by the per-project ({@link #searchDocuments}) and global
     * ({@link #searchDocumentsGlobal}) hybrid search paths so both compute identical
     * scores for identical input rankings — extracting this keeps the fusion math in
     * exactly one place (regression: existing per-project search tests).</p>
     *
     * @param textResults documents matched by the text LIKE path, in query order
     * @param vectorHits  rows of {@code [Long id, Double similarity]} from the vector path
     * @return map of document ID to fused RRF score (higher = more relevant)
     */
    private Map<Long, Double> fuseRrfScores(List<Document> textResults, List<Object[]> vectorHits) {
        Map<Long, Double> scores = new HashMap<>();
        int rank = 1;
        for (Document d : textResults) {
            scores.merge(d.getId(), 1.0 / (RRF_K + rank++), Double::sum);
        }
        rank = 1;
        for (Object[] hit : vectorHits) {
            scores.merge((Long) hit[0], 1.0 / (RRF_K + rank++), Double::sum);
        }
        return scores;
    }

    /**
     * Drop vector hits below the configured minimum cosine similarity (WIKI4AI-90).
     *
     * <p>The repository returns up to {@value VECTOR_TOP_N} rows ordered by
     * descending similarity, so filtering here is equivalent to a SQL-side
     * threshold: once a row falls below
     * {@code wiki4ai.search.semantic-min-similarity}, every later row does too.
     * The text path is untouched — when no vector hit qualifies, the query simply
     * degrades to text-only, which makes the "no results" empty state reachable
     * for genuinely unrelated queries instead of always returning up to the limit
     * of low-relevance semantic hits.</p>
     *
     * <p>A non-positive threshold disables filtering (pre-WIKI4AI-90 behaviour).</p>
     *
     * @param vectorHits rows of {@code [Long id, Double similarity]} from the vector path
     * @return only the rows whose similarity reaches the configured minimum
     */
    private List<Object[]> applySemanticThreshold(List<Object[]> vectorHits) {
        double min = searchProperties.getSemanticMinSimilarity();
        if (vectorHits.isEmpty() || min <= 0.0) {
            return vectorHits;
        }
        return vectorHits.stream()
                .filter(hit -> ((Number) hit[1]).doubleValue() >= min)
                .toList();
    }

    /** Context window size (characters per side) for global search excerpts. */
    private static final int EXCERPT_CONTEXT = 100;

    /**
     * Maximum length of a partial word an excerpt window may drop in order to land on
     * a word boundary (WIKI4AI-82). When the partial word at a window edge is longer
     * than this (pathological content such as minified code), the mid-word cut is kept
     * instead of discarding most of the window.
     */
    private static final int MAX_PARTIAL_WORD = 60;

    /**
     * Build a ~200-character excerpt for global search results: a window of
     * {@value EXCERPT_CONTEXT} characters on each side of the first (case-insensitive)
     * keyword occurrence, or the beginning of the content when the keyword does not
     * appear literally. Markdown markup is stripped before the window is built so
     * excerpts read as plain prose (WIKI4AI-82); whitespace runs are collapsed to
     * single spaces; window edges land on word boundaries when doing so drops at most
     * {@value MAX_PARTIAL_WORD} characters; ellipses mark truncated ends.
     */
    static String buildExcerpt(String content, String keyword) {
        if (content == null || content.isBlank()) {
            return "";
        }
        String normalized = stripMarkdownMarkup(content).replaceAll("\\s+", " ").trim();
        if (normalized.isEmpty()) {
            return "";
        }
        int idx = keyword == null ? -1 : normalized.toLowerCase().indexOf(keyword.toLowerCase());
        if (idx < 0) {
            // No literal keyword: leading window, word-boundary cut + trailing ellipsis.
            int end = Math.min(EXCERPT_CONTEXT * 2, normalized.length());
            end = backToWordBoundary(normalized, 0, end);
            return normalized.substring(0, end) + (end < normalized.length() ? "…" : "");
        }
        int keywordEnd = idx + keyword.length();
        int start = Math.max(0, idx - EXCERPT_CONTEXT);
        int end = Math.min(normalized.length(), keywordEnd + EXCERPT_CONTEXT);
        start = forwardToWordBoundary(normalized, idx, start);
        end = backToWordBoundary(normalized, keywordEnd, end);
        return (start > 0 ? "…" : "") + normalized.substring(start, end) + (end < normalized.length() ? "…" : "");
    }

    /**
     * Move {@code start} forward to just after the next space (dropping a leading
     * partial word), unless the partial word is longer than
     * {@value MAX_PARTIAL_WORD} or the boundary would fall at/after {@code protectTo}
     * (which must stay inside the window, e.g. the keyword start).
     */
    private static int forwardToWordBoundary(String text, int protectTo, int start) {
        if (start <= 0) {
            return start;
        }
        int ws = text.indexOf(' ', start);
        if (ws >= 0 && ws < protectTo && ws - start <= MAX_PARTIAL_WORD) {
            return ws + 1;
        }
        return start;
    }

    /**
     * Move {@code end} back to the last space before it (dropping a trailing partial
     * word), unless the partial word is longer than {@value MAX_PARTIAL_WORD} or the
     * boundary would fall at/before {@code protectFrom} (which must stay inside the
     * window, e.g. the keyword end).
     */
    private static int backToWordBoundary(String text, int protectFrom, int end) {
        if (end >= text.length()) {
            return end;
        }
        int ws = text.lastIndexOf(' ', end - 1);
        if (ws > protectFrom && end - ws <= MAX_PARTIAL_WORD) {
            return ws;
        }
        return end;
    }

    /**
     * Strip Markdown markup so search excerpts read as plain prose (WIKI4AI-82):
     * code-fence markers, images (keep alt text), links (keep link text), wiki links
     * {@code [[Target|alias]]} (keep alias/target), heading markers, list bullets and
     * ordered-list numbers, horizontal rules, blockquote markers, emphasis /
     * strikethrough markers, inline-code backticks and stray HTML tags. The content
     * between the markup is preserved.
     */
    static String stripMarkdownMarkup(String content) {
        String text = content;
        // Fenced code blocks: drop the fence marker lines, keep the code text.
        text = text.replaceAll("(?m)^\\s*```.*$", " ");
        // Horizontal rules (---, ***, ___).
        text = text.replaceAll("(?m)^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$", " ");
        // Images ![alt](url) → alt (or a space when there is no alt).
        text = text.replaceAll("!\\[([^\\]]*)]\\([^)]*\\)", "$1");
        // Links [text](url) → text.
        text = text.replaceAll("\\[([^\\]]+)]\\([^)]*\\)", "$1");
        // Wiki links [[Target|alias]] → alias, then [[Target]] → Target.
        text = text.replaceAll("\\[\\[[^\\]|]+\\|([^\\]]+)\\]\\]", "$1");
        text = text.replaceAll("\\[\\[([^\\]]+)\\]\\]", "$1");
        // Heading markers (# .. ######) at line starts.
        text = text.replaceAll("(?m)^\\s{0,3}#{1,6}\\s+", " ");
        // List bullets (-, *, +) and ordered-list numbers (1., 1)) at line starts.
        text = text.replaceAll("(?m)^\\s*(?:[-*+]|\\d+[.)])\\s+", " ");
        // Blockquote markers.
        text = text.replaceAll("(?m)^\\s*>+\\s?", " ");
        // Bold / strikethrough / italic marker pairs (non-greedy).
        text = text.replaceAll("\\*\\*(.+?)\\*\\*", "$1");
        text = text.replaceAll("__(.+?)__", "$1");
        text = text.replaceAll("~~(.+?)~~", "$1");
        text = text.replaceAll("(?<![*\\w])\\*([^*\\s][^*]*?)\\*(?![*\\w])", "$1");
        // Inline-code backticks (any remaining).
        text = text.replace("`", "");
        // Stray HTML tags.
        text = text.replaceAll("<[^>]{1,200}>", " ");
        return text;
    }

    // ==================== MOVE/COPY OPERATIONS ====================

    /**
     * Move a document from its current project to a target project.
     *
     * <p>Permissions: UPDATE + DELETE on the source project, CREATE on the target project
     * (WIKI4AI-197 commit 12). The target check used to be READ, which the wiki grants to
     * every authenticated user, so a logged-in reader could move a document into a project
     * they had no write access to. A move lands content in the target exactly the way a
     * copy does, and {@link #copyDocument} already required CREATE there.</p>
     *
     * <p>Anonymous callers are exempt from every project check, as everywhere in this
     * service — see {@code PermissionService.checkPermission}.</p>
     */
    @Transactional
    public DocumentDTO moveDocument(Long sourceProjectId, String slug, String targetProjectSlug, String username) {
        User user = resolveUser(username);

        // Find the document in the source project (legacy 404 when missing)
        Document document = documentRepository.findBySlugAndProjectId(slug, sourceProjectId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Document not found with slug '" + slug + "' in project " + sourceProjectId));

        // WIKI4AI-99: a foreign private source project or document is 404 — before the
        // permission checks, so that a 403 never reveals existence.
        checkProjectVisibleForCreate(document.getProject(), user);
        checkDocumentVisible(document, user);

        // Check permissions: UPDATE + DELETE on source, CREATE on target.
        permissionService.checkPermission(username, sourceProjectId, Permission.UPDATE);
        permissionService.checkPermission(username, sourceProjectId, Permission.DELETE);

        // Find the target project by slug (a foreign private target is 404 as well)
        Project targetProject = projectRepository.findBySlug(targetProjectSlug)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Target project not found with slug: " + targetProjectSlug));
        checkProjectVisibleForCreate(targetProject, user);

        // WIKI4AI-197 commit 12: the target needs CREATE, not READ. READ is granted to
        // every authenticated user by wiki convention, so "READ on target" meant anyone
        // logged in could drop a document into a project they may only look at — and the
        // document then inherits a project they cannot edit. A move is a write into the
        // target: it is the same effect copyDocument already requires CREATE for.
        permissionService.checkPermission(username, targetProject.getId(), Permission.CREATE);

        // Cannot move to the same project
        if (sourceProjectId.equals(targetProject.getId())) {
            throw new IllegalArgumentException(
                    "Cannot move document to the same project it already belongs to");
        }

        // Check title uniqueness in target project
        if (documentRepository.findByProjectIdAndTitle(targetProject.getId(), document.getTitle()).isPresent()) {
            throw new IllegalArgumentException(
                    "A document with this title already exists in the target project");
        }

        // Remove all links — they become cross-project after the move
        document.getLinkedDocuments().clear();

        // Also remove incoming links from documents still in the source project
        List<Document> backlinkers = documentRepository.findByLinkedDocumentsId(document.getId());
        for (Document backlinker : backlinkers) {
            if (backlinker.getProject().getId().equals(sourceProjectId)) {
                backlinker.removeLinkedDocument(document);
                documentRepository.save(backlinker);
            }
        }

        // Assign to target project
        document.setProject(targetProject);
        // WIKI4AI-134: a move rewrites the document's project — it is an update.
        document.setUpdatedByActorId(requestActorResolver.currentAttributionActorId(username));
        Document saved = documentRepository.save(document);
        return convertToDTO(saved);
    }

    /**
     * Copy a document to a target project (or the same project if no target specified).
     * Requires UPDATE on source project, CREATE on target project.
     */
    @Transactional
    public DocumentDTO copyDocument(Long sourceProjectId, String slug, String targetProjectSlug, String username) {
        User user = resolveUser(username);

        // Find the source document (legacy 404 when missing)
        Document source = documentRepository.findBySlugAndProjectId(slug, sourceProjectId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Document not found with slug '" + slug + "' in project " + sourceProjectId));

        // WIKI4AI-99: a foreign private source project or document is 404 — before the
        // permission check, so that a 403 never reveals existence.
        checkProjectVisibleForCreate(source.getProject(), user);
        checkDocumentVisible(source, user);

        // Check permission on source project
        permissionService.checkPermission(username, sourceProjectId, Permission.UPDATE);

        // Determine target project (a foreign private target is 404 as well)
        Project targetProject;
        if (targetProjectSlug == null || targetProjectSlug.isBlank()) {
            targetProject = source.getProject();
        } else {
            targetProject = projectRepository.findBySlug(targetProjectSlug)
                    .orElseThrow(() -> new EntityNotFoundException(
                            "Target project not found with slug: " + targetProjectSlug));
            checkProjectVisibleForCreate(targetProject, user);
        }

        // Check CREATE permission on target project
        permissionService.checkPermission(username, targetProject.getId(), Permission.CREATE);

        // Generate unique copy title: "{title} (copy)", "{title} (copy 2)", etc.
        String copyTitle = generateUniqueCopyTitle(source.getTitle(), targetProject.getId());

        // Create new document — same content, no links. WIKI4AI-99: the copy inherits
        // the source's visibility (a private original must not leak into a public copy)
        // and is owned by the copying user.
        Document copy = new Document();
        copy.setTitle(copyTitle);
        copy.setContent(source.getContent());
        copy.setProject(targetProject);
        copy.setVisibility(source.getVisibility() != null ? source.getVisibility() : Document.VISIBILITY_PUBLIC);
        if (user != null) {
            copy.setOwner(user);
        }
        // WIKI4AI-134: a copy is a new document — its creating actor is the caller.
        copy.setCreatedByActorId(requestActorResolver.currentAttributionActorId(username));
        // WIKI4AI-184: the copy lands at the top of the TARGET project's manual order.
        // WIKI4AI-197 commit 11: under the target project's ordering lock.
        lockProjectList(targetProject.getId());
        copy.setSortOrder(documentRepository.minSortOrderForProject(targetProject.getId()) - 1);

        Document saved = documentRepository.save(copy);
        embeddingQueueService.enqueueFor(saved); // WIKI4AI-197 c17: queued, embedded after commit
        return convertToDTO(saved);
    }

    // ==================== UTILITY METHODS (no permission check needed) ====================

    /**
     * Extract a document title from an uploaded filename.
     */
    public static String extractTitleFromFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            return "";
        }

        String name = filename;
        int lastDot = name.lastIndexOf('.');
        if (lastDot > 0) {
            String extension = name.substring(lastDot + 1).toLowerCase();
            if ("md".equals(extension) || "markdown".equals(extension)) {
                name = name.substring(0, lastDot);
            }
        }

        // Trim whitespace from the result
        return name.trim();
    }

    /**
     * Generate a unique copy title by appending " (copy)" or " (copy N)" to the original title.
     */
    private String generateUniqueCopyTitle(String originalTitle, Long targetProjectId) {
        int suffix = 1;
        String candidate = originalTitle + " (copy)";

        while (documentRepository.findByProjectIdAndTitle(targetProjectId, candidate).isPresent()) {
            suffix++;
            candidate = originalTitle + " (copy " + suffix + ")";
        }

        return candidate;
    }

    /**
     * Convert Document entity to DTO (includes ownerId and visibility, WIKI4AI-99).
     */
    private DocumentDTO convertToDTO(Document document) {
        List<Long> linkedDocIds = document.getLinkedDocuments().stream()
                .map(Document::getId)
                .collect(Collectors.toList());

        return DocumentDTO.builder()
                .id(document.getId())
                .title(document.getTitle())
                .slug(document.getSlug())
                .content(document.getContent())
                .projectId(document.getProject().getId())
                .ownerId(document.getOwner() != null ? document.getOwner().getId() : null)
                .visibility(document.getVisibility() != null ? document.getVisibility() : Document.VISIBILITY_PUBLIC)
                .pinned(document.isPinned())
                .sortOrder(document.getSortOrder())
                .linkedDocuments(linkedDocIds)
                .createdAt(document.getCreatedAt())
                .updatedAt(document.getUpdatedAt())
                .version(document.getVersion() != null ? document.getVersion() : 0L)
                .createdByActorId(document.getCreatedByActorId())
                .updatedByActorId(document.getUpdatedByActorId())
                .build();
    }

    /**
     * Convert Document entity to lightweight Summary DTO (without content field).
     * Used for paginated list responses to keep payloads small.
     */
    private DocumentSummaryDTO convertToSummaryDTO(Document document) {
        List<Long> linkedDocIds = document.getLinkedDocuments().stream()
                .map(Document::getId)
                .collect(Collectors.toList());

        return DocumentSummaryDTO.builder()
                .id(document.getId())
                .title(document.getTitle())
                .slug(document.getSlug())
                .projectId(document.getProject().getId())
                .ownerId(document.getOwner() != null ? document.getOwner().getId() : null)
                .visibility(document.getVisibility() != null ? document.getVisibility() : Document.VISIBILITY_PUBLIC)
                .pinned(document.isPinned())
                .sortOrder(document.getSortOrder())
                .linkedDocuments(linkedDocIds)
                .createdAt(document.getCreatedAt())
                .updatedAt(document.getUpdatedAt())
                .build();
    }

    // ==================== BACKWARD COMPATIBILITY OVERLOADS (no username param) ====================
    // These delegate to the permission-aware methods with null username, which skips permission checks.
    // Used by existing unit tests that don't set up security context.

    public List<DocumentDTO> getDocumentsByProject(Long projectId) {
        return getDocumentsByProject(projectId, null);
    }

    public Page<DocumentSummaryDTO> getDocumentsByProjectPaginated(Long projectId, Pageable pageable) {
        return getDocumentsByProjectPaginated(projectId, pageable, null);
    }

    public DocumentDTO getDocumentById(Long id) {
        return getDocumentById(id, null);
    }

    public DocumentDTO getDocument(Long projectId, String slug) {
        return getDocument(projectId, slug, null);
    }

    @Transactional
    public DocumentDTO createDocument(Long projectId, DocumentCreateDTO dto) {
        return createDocument(projectId, dto, null);
    }

    @Transactional
    public DocumentDTO uploadDocument(Long projectId, String filename, String content) {
        return uploadDocument(projectId, filename, content, null);
    }

    @Transactional
    public DocumentDTO updateDocument(Long id, DocumentUpdateDTO dto) {
        return updateDocument(id, dto, null);
    }

    @Transactional
    public DocumentDTO updateDocumentBySlug(Long projectId, String slug, DocumentUpdateDTO dto) {
        return updateDocumentBySlug(projectId, slug, dto, null);
    }

    @Transactional
    public void deleteDocument(Long id) {
        deleteDocument(id, null);
    }

    @Transactional
    public void deleteDocumentBySlug(Long projectId, String slug) {
        deleteDocumentBySlug(projectId, slug, null);
    }

    public List<DocumentDTO> searchDocuments(Long projectId, String keyword) {
        return searchDocuments(projectId, keyword, null);
    }

    @Transactional
    public DocumentDTO addLink(Long sourceDocId, Long targetDocId) {
        return addLink(sourceDocId, targetDocId, null);
    }

    @Transactional
    public void removeLink(Long sourceDocId, Long targetDocId) {
        removeLink(sourceDocId, targetDocId, null);
    }

    public List<DocumentDTO> getLinkedDocuments(Long docId) {
        return getLinkedDocuments(docId, null);
    }

    public List<DocumentDTO> getBacklinks(Long docId) {
        return getBacklinks(docId, null);
    }

    public DocumentContentDTO getDocumentContent(Long projectId, String slug) {
        return getDocumentContent(projectId, slug, null);
    }

    @Transactional
    public DocumentDTO moveDocument(Long sourceProjectId, String slug, String targetProjectSlug) {
        return moveDocument(sourceProjectId, slug, targetProjectSlug, null);
    }

    @Transactional
    public DocumentDTO copyDocument(Long sourceProjectId, String slug, String targetProjectSlug) {
        return copyDocument(sourceProjectId, slug, targetProjectSlug, null);
    }
}
