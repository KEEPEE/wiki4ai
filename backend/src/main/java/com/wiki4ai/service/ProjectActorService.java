package com.wiki4ai.service;

import com.wiki4ai.dto.ProjectActorAssignDTO;
import com.wiki4ai.dto.ProjectActorDTO;
import com.wiki4ai.dto.ProjectActorUpdateAliasDTO;
import com.wiki4ai.dto.ProjectActorUpdateRoleDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.ProjectEscalationPolicy;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectEscalationPolicyRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Service layer for project actor assignments (WIKI4AI-132).
 * <p>
 * Handles the CRUD of {@code project_actors} rows, validation of {@code role}
 * (400), duplicate assignments (409), unknown project or actor (404) and — the
 * core of this story — the enforcement of the project's actor roles.
 * <p>
 * <b>Who may manage a project's actors?</b> Only a caller holding the
 * {@code admin} role for that project, which means exactly one of:
 * <ol>
 *   <li>the project's owner ({@code projects.owner_id}, same resolution as
 *       {@code ProjectService.canSeePrivate}),</li>
 *   <li>an ADMIN user ({@code users.role = 'ADMIN'}),</li>
 *   <li>a caller who owns an actor that has a {@code project_actors} row with
 *       {@code role = 'admin'} in that project.</li>
 * </ol>
 * Anyone else gets 403 Forbidden. This is enforced HERE, not in SecurityConfig:
 * the JWT filter grants ROLE_USER to everyone, so role checks in the filter
 * chain are useless (SPEC rule 8).
 * <p>
 * <p>
 * <b>Role aliases (WIKI4AI-228, D-97)</b> are a name, not a capability. An actor
 * may additionally carry one of six aliases ({@code owner}, {@code director},
 * {@code manager}, {@code worker}, {@code reviewer}, {@code observer}) that says
 * what function they have in the project. {@link #hasAtLeast(Long, Long, String)}
 * reads {@code role} and only {@code role}, so assigning an alias can never widen
 * or narrow what the actor may write — granting a capability has to be an explicit
 * role write, never a side effect of naming somebody. One alias per project is held
 * by at most one actor: Postgres enforces it with the partial unique index of V31
 * and this service enforces it too, because the H2 test schema never sees that index.
 * <p>
 * Visibility follows {@code ProjectService} (WIKI4AI-99): someone else's private
 * project is reported as 404, so its existence is not revealed; public projects
 * are readable by anyone, writes still need the admin role.
 * <p>
 * {@link #getRole(Long, Long)} and {@link #hasAtLeast(Long, Long, String)} are
 * exposed for the later coordination stories (work items, events, comments):
 * they answer "what role does this actor have in this project" without any
 * HTTP involvement.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ProjectActorService {

    private final ProjectActorRepository projectActorRepository;
    private final ProjectRepository projectRepository;
    private final ActorRepository actorRepository;
    private final UserRepository userRepository;
    private final ProjectEscalationPolicyRepository escalationPolicyRepository;
    /**
     * WIKI4AI-141: both ADMIN-role branches in this class ({@link #canSeePrivate} and
     * {@link #isProjectAdmin}) are authorization decisions; they now run through
     * {@link EffectiveAdmin#mayActAsAdmin} so an agent token stops inheriting its
     * owner's role.
     */
    private final EffectiveAdmin effectiveAdmin;

    // ── Current-user resolution (same pattern as ActorService / ProjectService) ─

    /**
     * Resolve the requesting user from the authenticated username.
     * Returns null for anonymous callers (public read endpoints / test mode with
     * security disabled).
     */
    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    /**
     * Resolve the requesting user or reject the request (403) when no
     * authenticated user can be resolved. Used by every write operation.
     */
    private User requireUser(String username) {
        User user = resolveUser(username);
        if (user == null) {
            throw new AccessDeniedException("Authentication required");
        }
        return user;
    }

    // ── Project actors ────────────────────────────────────────────────────────

    /**
     * List the actors assigned to a project. The optional role filter accepts
     * 'viewer', 'worker', 'planner' or 'admin' (case-insensitive); an unknown
     * role is rejected with 400 so a typo cannot silently return an empty list.
     * <p>
     * Read follows project visibility: public projects are readable by anyone
     * (including anonymous callers, consistent with the public project
     * endpoints), private projects only by their owner or an ADMIN — anyone else
     * gets 404.
     */
    public List<ProjectActorDTO> listProjectActors(Long projectId, String role, String username) {
        User user = resolveUser(username);
        Project project = requireVisibleProject(projectId, user);

        List<ProjectActor> assignments;
        if (role == null || role.isBlank()) {
            assignments = projectActorRepository.findAllByProjectIdOrderByRoleAsc(project.getId());
        } else {
            // normalizeRole validates the value (400 for an unknown role) and
            // returns it lowercased.
            assignments = projectActorRepository.findByProjectIdAndRole(
                    project.getId(), normalizeRole(role));
        }

        return assignments.stream()
                .map(this::convertToDTO)
                .collect(Collectors.toList());
    }

    /**
     * WIKI4AI-224: ids of the actors assigned to a project, for the {@code projectId}
     * filter of {@code GET /api/v1/actors}. Same membership rows
     * ({@code project_actors}, V16) and the same visibility rule as
     * {@link #listProjectActors}: an unknown project, or a private project the caller
     * may not see, is 404 — so the two endpoints cannot disagree about who is a
     * member, and neither can leak a private project's roster.
     * <p>
     * Ids, not DTOs: the caller is listing actors and needs the set to filter by.
     */
    public List<Long> memberActorIds(Long projectId, String username) {
        User user = resolveUser(username);
        Project project = requireVisibleProject(projectId, user);
        return projectActorRepository.findByProjectId(project.getId()).stream()
                .map(ProjectActor::getActorId)
                .collect(Collectors.toList());
    }

    /**
     * Assign an actor to a project. Requires the project's admin role.
     * Validation: unknown project or unknown actor is 404, an archived actor
     * cannot be assigned (400), an unknown role is 400, an actor that is already
     * assigned is 409 Conflict. An omitted role defaults to 'viewer'.
     */
    @Transactional
    public ProjectActorDTO assignActor(Long projectId, ProjectActorAssignDTO dto, String username) {
        User user = requireUser(username);
        Project project = requireProject(projectId);
        checkProjectVisible(project, user);
        requireProjectAdmin(project, user, "assign actors of");

        if (dto == null || dto.getActorId() == null) {
            throw new BadRequestException("Actor id is required");
        }
        Long actorId = dto.getActorId();

        Actor actor = requireActor(actorId);
        if (Actor.STATUS_ARCHIVED.equals(actor.getStatus())) {
            throw new BadRequestException(
                    "Actor '" + actor.getHandle() + "' is archived and cannot be assigned to a project");
        }

        String role = normalizeRole(dto.getRole());

        if (projectActorRepository.existsByProjectIdAndActorId(project.getId(), actorId)) {
            // GlobalExceptionHandler maps IllegalArgumentException -> 409 Conflict.
            throw new IllegalArgumentException(
                    "Actor " + actorId + " is already assigned to project " + project.getId());
        }

        ProjectActor assignment = new ProjectActor();
        assignment.setProjectId(project.getId());
        assignment.setActorId(actorId);
        assignment.setRole(role);

        return convertToDTO(saveAssignment(assignment, project.getId(), actorId));
    }

    /**
     * Change the role an actor has in a project. Requires the project's admin
     * role. Unknown project is 404, an actor that is not assigned to the project
     * is 404, an unknown role is 400.
     */
    @Transactional
    public ProjectActorDTO updateRole(Long projectId, Long actorId,
                                      ProjectActorUpdateRoleDTO dto, String username) {
        User user = requireUser(username);
        Project project = requireProject(projectId);
        checkProjectVisible(project, user);
        requireProjectAdmin(project, user, "change actors of");

        if (dto == null || dto.getRole() == null || dto.getRole().isBlank()) {
            throw new BadRequestException("Role is required");
        }
        String role = normalizeRole(dto.getRole());

        ProjectActor assignment = requireAssignment(project.getId(), actorId);
        assignment.setRole(role);

        return convertToDTO(saveAssignment(assignment, project.getId(), actorId));
    }

    /**
     * Assign — or clear — the role alias of an actor in a project
     * (WIKI4AI-228, D-97). Requires the project's admin role.
     * <p>
     * Errors: unknown project / unassigned actor 404; an alias outside the six
     * 400 with the allowed list spelled out, because the caller is usually an agent
     * acting on that message; an alias already held by a <em>different</em> actor in
     * the same project 409 naming the current holder, so the fix is obvious.
     * <p>
     * Clearing is a first-class operation: {@code roleAlias} null or blank removes
     * the alias. Moving an alias to another actor is therefore two calls (clear,
     * then assign) — between them the project has no holder for that alias, which is
     * honest but not atomic. An atomic move is a deliberate follow-up, not something
     * to invent here.
     * <p>
     * When the alias is {@code director}, the project's escalation policy keeps a
     * mirror of this assignment in the same transaction, so a reader of the policy
     * sees the same answer as a reader of the actor rows. The alias is the source of
     * truth; the mirror is written only through this method.
     */
    @Transactional
    public ProjectActorDTO assignRoleAlias(Long projectId, Long actorId,
                                           ProjectActorUpdateAliasDTO dto, String username) {
        User user = requireUser(username);
        Project project = requireProject(projectId);
        checkProjectVisible(project, user);
        requireProjectAdmin(project, user, "assign aliases of");

        if (dto == null) {
            throw new BadRequestException("A body with 'roleAlias' is required; "
                    + "send \"roleAlias\": null to clear an alias");
        }
        String alias = normalizeAlias(dto.getRoleAlias());

        ProjectActor assignment = requireAssignment(project.getId(), actorId);

        if (alias != null) {
            projectActorRepository.findByProjectIdAndRoleAlias(project.getId(), alias)
                    .filter(holder -> !holder.getActorId().equals(actorId))
                    .ifPresent(holder -> {
                        // GlobalExceptionHandler maps IllegalArgumentException -> 409 Conflict.
                        throw new IllegalArgumentException(
                                "Actor " + holder.getActorId() + " already holds the alias '"
                                        + alias + "' in project " + project.getId()
                                        + " — one actor per project per alias. Clear it there"
                                        + " first, or choose another alias.");
                    });
        }

        assignment.setRoleAlias(alias);
        ProjectActor saved = saveAssignment(assignment, project.getId(), actorId);
        syncDirectorMirror(project.getId(), actorId, alias);
        return convertToDTO(saved);
    }

    /**
     * Remove an actor from a project. Requires the project's admin role.
     * Unknown project or an actor that is not assigned is 404.
     */
    @Transactional
    public void removeActor(Long projectId, Long actorId, String username) {
        User user = requireUser(username);
        Project project = requireProject(projectId);
        checkProjectVisible(project, user);
        requireProjectAdmin(project, user, "remove actors of");

        ProjectActor assignment = requireAssignment(project.getId(), actorId);
        projectActorRepository.delete(assignment);
    }

    // ── Role queries for the coordination layer ───────────────────────────────

    /**
     * The role the given actor has in the given project, or null when the actor
     * is not assigned to it. Reports the stored assignment as-is — it does not
     * answer whether the actor may currently act (see {@link #hasAtLeast}).
     *
     * @param projectId project id
     * @param actorId   actor id
     * @return 'viewer' | 'worker' | 'planner' | 'admin', or null when unassigned
     */
    public String getRole(Long projectId, Long actorId) {
        if (projectId == null || actorId == null) {
            return null;
        }
        return projectActorRepository.findByProjectIdAndActorId(projectId, actorId)
                .map(ProjectActor::getRole)
                .orElse(null);
    }

    /**
     * Whether the actor's role in the project is at least the required role in
     * the ordering viewer &lt; worker &lt; planner &lt; admin.
     * <p>
     * An actor that is not assigned to the project has no role and never passes.
     * An actor whose registry status is 'archived' is kept for history and is
     * not usable for new work, so it never passes either — its stored role is
     * still visible through {@link #getRole}.
     *
     * @param projectId    project id
     * @param actorId      actor id
     * @param requiredRole 'viewer' | 'worker' | 'planner' | 'admin'
     * @return true when the actor holds at least the required role
     */
    public boolean hasAtLeast(Long projectId, Long actorId, String requiredRole) {
        String required = normalizeRole(requiredRole);
        String actual = getRole(projectId, actorId);
        if (actual == null || roleRank(actual) < roleRank(required)) {
            return false;
        }
        // Archived actors are not usable for new work (V15 semantics).
        return actorRepository.findById(actorId)
                .map(actor -> !Actor.STATUS_ARCHIVED.equals(actor.getStatus()))
                .orElse(false);
    }

    // ── Access and lookup helpers ─────────────────────────────────────────────

    /**
     * Load a project or fail with 404 Not Found.
     */
    private Project requireProject(Long projectId) {
        if (projectId == null) {
            throw new EntityNotFoundException("Project not found with id: null");
        }
        return projectRepository.findById(projectId)
                .orElseThrow(() -> new EntityNotFoundException("Project not found with id: " + projectId));
    }

    /**
     * Load a project and enforce visibility (WIKI4AI-99 pattern from
     * ProjectService): public projects pass for everyone, private projects only
     * for their owner or an ADMIN — anyone else gets 404 so the existence of
     * someone else's private project is not revealed.
     */
    /**
     * Shared read door for other services in this package (WIKI4AI-228): resolve
     * the caller, load the project, apply the visibility rule. Someone else's
     * private project is 404, so its existence is not revealed.
     * <p>
     * Package-private on purpose. The visibility and admin rules must have ONE
     * implementation: a second service that re-derived them would be a second
     * source of truth, and the two would drift exactly like the comment-kind
     * vocabulary does between Java and the MCP server.
     */
    Project requireVisibleProject(Long projectId, String username) {
        User user = resolveUser(username);
        Project project = requireProject(projectId);
        checkProjectVisible(project, user);
        return project;
    }

    /**
     * Shared write door: the read door plus the project-admin check. Returns the
     * project so the caller can keep using it without re-loading.
     */
    Project requireVisibleProjectForAdmin(Long projectId, String username, String action) {
        User user = resolveUser(username);
        Project project = requireProject(projectId);
        checkProjectVisible(project, user);
        requireProjectAdmin(project, user, action);
        return project;
    }

    private Project requireVisibleProject(Long projectId, User user) {
        Project project = requireProject(projectId);
        checkProjectVisible(project, user);
        return project;
    }

    /**
     * Whether the given user may see a private project: its owner or an ADMIN.
     * Same rule as {@code ProjectService.canSeePrivate}.
     */
    private boolean canSeePrivate(Project project, User user) {
        if (user == null) {
            return false;
        }
        boolean isOwner = project.getOwner() != null
                && user.getId() != null && user.getId().equals(project.getOwner().getId());
        return isOwner || effectiveAdmin.mayActAsAdmin(user);
    }

    private void checkProjectVisible(Project project, User user) {
        if (!Project.VISIBILITY_PRIVATE.equals(project.getVisibility())) {
            return;
        }
        if (!canSeePrivate(project, user)) {
            throw new EntityNotFoundException("Project not found with id: " + project.getId());
        }
    }

    /**
     * Enforce the admin role for actor management (the core rule of this story).
     * Allowed: the project owner, an ADMIN user, or a caller who owns an actor
     * that holds {@code role='admin'} in this project. Anyone else gets 403.
     */
    private void requireProjectAdmin(Project project, User user, String action) {
        if (isProjectAdmin(project, user)) {
            return;
        }
        throw new AccessDeniedException(
                "You can only " + action + " projects when you hold the 'admin' actor role "
                        + "(or you own the project, or you are an ADMIN user)");
    }

    /**
     * Whether the user holds the project's admin role by any of the three ways
     * described on the class level.
     */
    private boolean isProjectAdmin(Project project, User user) {
        if (user == null) {
            return false;
        }
        if (effectiveAdmin.mayActAsAdmin(user)) {
            return true;
        }
        if (project.getOwner() != null
                && user.getId() != null && user.getId().equals(project.getOwner().getId())) {
            return true;
        }
        return callerOwnsAdminActor(project, user);
    }

    /**
     * Third way of holding the admin role: the caller owns an actor that has a
     * project_actors row with role='admin' in this project. Checked through the
     * project's admin assignments (usually a handful of rows) instead of an
     * {@code IN (...)} query, so a caller owning no actor at all cannot produce
     * an empty IN list.
     */
    private boolean callerOwnsAdminActor(Project project, User user) {
        List<ProjectActor> admins = projectActorRepository.findByProjectIdAndRole(
                project.getId(), ProjectActor.ROLE_ADMIN);
        if (admins.isEmpty()) {
            return false;
        }
        List<Long> adminActorIds = admins.stream()
                .map(ProjectActor::getActorId)
                .collect(Collectors.toList());
        return actorRepository.findAllById(adminActorIds).stream()
                .anyMatch(actor -> user.getId() != null
                        && user.getId().equals(actor.getOwnerUserId()));
    }

    /**
     * Load an actor or fail with 404 Not Found.
     */
    private Actor requireActor(Long actorId) {
        return actorRepository.findById(actorId)
                .orElseThrow(() -> new EntityNotFoundException("Actor not found with id: " + actorId));
    }

    /**
     * Load the assignment of an actor to a project, or fail with 404 Not Found
     * (an actor that is not assigned to the project has no role to change).
     */
    private ProjectActor requireAssignment(Long projectId, Long actorId) {
        return projectActorRepository.findByProjectIdAndActorId(projectId, actorId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Actor " + actorId + " is not assigned to project " + projectId));
    }

    /**
     * Save the assignment, translating a UNIQUE-constraint violation into the
     * same 409 shape the pre-check produces. The pre-check covers the normal
     * case; this covers two concurrent requests racing for the same pair.
     */
    private ProjectActor saveAssignment(ProjectActor assignment, Long projectId, Long actorId) {
        try {
            return projectActorRepository.save(assignment);
        } catch (DataIntegrityViolationException e) {
            // GlobalExceptionHandler maps IllegalArgumentException -> 409 Conflict.
            throw new IllegalArgumentException(
                    "Actor " + actorId + " is already assigned to project " + projectId);
        }
    }

    // ── Validation helpers ────────────────────────────────────────────────────

    /**
     * Normalize and validate the role ('viewer' | 'worker' | 'planner' | 'admin');
     * null/blank defaults to 'viewer'.
     */
    /**
     * Normalize an alias: trim, lowercase, null/blank means "clear". An alias
     * outside the six is 400 with the list spelled out — the caller is usually an
     * agent that acts on exactly that sentence.
     */
    private String normalizeAlias(String alias) {
        if (alias == null || alias.isBlank()) {
            return null;
        }
        String normalized = alias.trim().toLowerCase(Locale.ROOT);
        if (!ProjectActor.ALIASES.contains(normalized)) {
            throw new BadRequestException("Invalid role alias '" + alias
                    + "'. Allowed values: " + String.join(", ", ProjectActor.ALIASES)
                    + " (or null to clear)");
        }
        return normalized;
    }

    /**
     * Keep the policy's {@code directorActorId} mirror in step with the alias, in
     * the caller's transaction. The alias is the source of truth: the mirror is set
     * when this actor becomes the director and dropped when the actor stops being
     * one, and nothing here can invent a director that no alias names.
     */
    private void syncDirectorMirror(Long projectId, Long actorId, String alias) {
        boolean becomesDirector = ProjectActor.ALIAS_DIRECTOR.equals(alias);
        ProjectEscalationPolicy policy = escalationPolicyRepository.findById(projectId).orElse(null);

        if (policy == null) {
            if (!becomesDirector) {
                return;
            }
            policy = ProjectEscalationPolicy.builder().projectId(projectId).build();
        }

        if (becomesDirector) {
            policy.setDirectorActorId(actorId);
        } else if (actorId.equals(policy.getDirectorActorId())) {
            policy.setDirectorActorId(null);
        } else {
            return;
        }
        escalationPolicyRepository.save(policy);
    }

    private String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return ProjectActor.ROLE_VIEWER;
        }
        String normalized = role.trim().toLowerCase(Locale.ROOT);
        if (!ProjectActor.ROLE_VIEWER.equals(normalized)
                && !ProjectActor.ROLE_WORKER.equals(normalized)
                && !ProjectActor.ROLE_PLANNER.equals(normalized)
                && !ProjectActor.ROLE_ADMIN.equals(normalized)) {
            throw new BadRequestException("Invalid role '" + role
                    + "'. Allowed values: 'viewer', 'worker', 'planner', 'admin'");
        }
        return normalized;
    }

    /**
     * Rank of a role in the permission ordering. An unknown role ranks lowest,
     * so it can never satisfy a requirement.
     */
    private static int roleRank(String role) {
        if (role == null) {
            return 0;
        }
        return switch (role) {
            case ProjectActor.ROLE_VIEWER -> 1;
            case ProjectActor.ROLE_WORKER -> 2;
            case ProjectActor.ROLE_PLANNER -> 3;
            case ProjectActor.ROLE_ADMIN -> 4;
            default -> 0;
        };
    }

    // ── DTO conversion (manual — this project does not use MapStruct) ─────────

    /**
     * Convert a ProjectActor entity to its DTO.
     */
    private ProjectActorDTO convertToDTO(ProjectActor assignment) {
        return ProjectActorDTO.builder()
                .id(assignment.getId())
                .projectId(assignment.getProjectId())
                .actorId(assignment.getActorId())
                .role(assignment.getRole())
                .roleAlias(assignment.getRoleAlias())
                .createdAt(assignment.getCreatedAt())
                .build();
    }
}
