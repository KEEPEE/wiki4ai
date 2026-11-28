package com.wiki4ai.model;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * JPA Entity representing an actor assigned to a project (WIKI4AI-132).
 * <p>
 * One row per (project, actor) pair — the DB UNIQUE constraint
 * {@code uq_project_actor} (V16) makes a second assignment of the same actor to
 * the same project impossible, which the service reports as 409 Conflict.
 * <p>
 * {@code role} is the project-scoped capability of the actor:
 * {@code viewer} &lt; {@code worker} &lt; {@code planner} &lt; {@code admin}. Only an
 * {@code admin} (or the project owner, or an ADMIN user) may change the project's
 * actors; that rule is enforced in {@code ProjectActorService}, not in
 * SecurityConfig, because the JWT filter grants ROLE_USER to everyone.
 * <p>
 * {@code projectId} and {@code actorId} are plain ids rather than JPA
 * associations, matching how {@link Actor#ownerUserId} references the users
 * table: the join rows stay readable and the DB owns the cascade behaviour
 * (ON DELETE CASCADE on both columns, V16).
 * <p>
 * Timestamps use {@link LocalDateTime}, matching the {@code TIMESTAMP} column of
 * the V16 migration — with {@code spring.jpa.hibernate.ddl-auto=validate} the
 * entity and the migration must agree on the JDBC type or the backend fails at
 * startup.
 */
@Entity
@Table(name = "project_actors")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class ProjectActor {

    /** Role: read-only access to the project's data. */
    public static final String ROLE_VIEWER = "viewer";

    /** Role: may do the work the project assigns. */
    public static final String ROLE_WORKER = "worker";

    /** Role: may plan and arrange work items. */
    public static final String ROLE_PLANNER = "planner";

    /** Role: may manage the project's actors (assign, change role, remove). */
    public static final String ROLE_ADMIN = "admin";

    // ── Role aliases (WIKI4AI-228, D-97) ─────────────────────────────────────
    //
    // D-97: „Nič sa nepremenúva. Nové mená rolí sú aditívne aliasy na existujúci
    // strop (observer→viewer, reviewer→worker, manager→planner, owner/director→admin).
    // API vracia pôvodnú rolu a alias len pridáva do nového poľa.“
    //
    // An alias names the FUNCTION a person has in the project (who is the director,
    // who is the reviewer). It is not a capability: ProjectActorService.hasAtLeast
    // reads `role` and only `role`, so granting an alias can never widen or narrow
    // what an actor may write. That is asserted by a test, because the difference
    // between „this is the director“ and „the director may therefore do X“ is exactly
    // where a permission bug would hide.

    /** Alias: the human owner of the project, holder of the reserved categories. */
    public static final String ALIAS_OWNER = "owner";

    /** Alias: decides on behalf of the owner within the project's mandate. */
    public static final String ALIAS_DIRECTOR = "director";

    /** Alias: arranges work for others. */
    public static final String ALIAS_MANAGER = "manager";

    /** Alias: does the work. Same word as the role, kept as an alias for symmetry. */
    public static final String ALIAS_WORKER = "worker";

    /** Alias: reviews others' merge requests and work items. */
    public static final String ALIAS_REVIEWER = "reviewer";

    /** Alias: reads only. */
    public static final String ALIAS_OBSERVER = "observer";

    /**
     * The role each alias normally pairs with, exactly as D-97 maps it. Informational:
     * the API reports it so an admin who assigns `director` to an actor whose role is
     * `viewer` can see the mismatch and fix the assignment deliberately. Nothing in
     * the backend raises or lowers a role because of this map — a capability change
     * has to be an explicit write, never a side effect of naming somebody.
     */
    public static final Map<String, String> ALIAS_TO_ROLE = Map.of(
            ALIAS_OWNER, ROLE_ADMIN,
            ALIAS_DIRECTOR, ROLE_ADMIN,
            ALIAS_MANAGER, ROLE_PLANNER,
            ALIAS_WORKER, ROLE_WORKER,
            ALIAS_REVIEWER, ROLE_WORKER,
            ALIAS_OBSERVER, ROLE_VIEWER);

    /** The six aliases the V31 CHECK constraint allows, in the order D-97 lists them. */
    public static final Set<String> ALIASES = new LinkedHashSet<>(
            List.of(ALIAS_OWNER, ALIAS_DIRECTOR, ALIAS_MANAGER,
                    ALIAS_WORKER, ALIAS_REVIEWER, ALIAS_OBSERVER));

    /**
     * The role an alias pairs with, or null when the alias is not one of the six.
     * Never throws, so a caller can use it to describe an invalid value.
     */
    public static String roleForAlias(String alias) {
        if (alias == null) {
            return null;
        }
        return ALIAS_TO_ROLE.get(alias.trim().toLowerCase());
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Project the actor is assigned to (projects table, ON DELETE CASCADE). */
    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /** Assigned actor (actors table, ON DELETE CASCADE). */
    @Column(name = "actor_id", nullable = false)
    private Long actorId;

    /** 'viewer' | 'worker' | 'planner' | 'admin'. */
    @Column(name = "role", nullable = false, length = 16)
    private String role;

    /**
     * 'owner' | 'director' | 'manager' | 'worker' | 'reviewer' | 'observer', or null
     * when the actor carries no alias. Additive column of V31 (WIKI4AI-228): the
     * stored {@code role} above is unchanged by it and remains the only thing the
     * capability checks read. At most one actor per project may hold a given alias —
     * enforced in Postgres by the partial unique index {@code uq_pa_project_role_alias}
     * and in the service, because the H2 test schema is generated from entities and
     * never sees that index.
     */
    @Column(name = "role_alias", length = 16)
    private String roleAlias;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /**
     * Set the project id. Assigned by the service from the path, never from the
     * request body.
     */
    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    /**
     * Set the actor id.
     */
    public void setActorId(Long actorId) {
        this.actorId = actorId;
    }

    /**
     * Set the role. The value is validated by the service layer before it
     * reaches here (an unknown role is a 400 Bad Request).
     */
    public void setRole(String role) {
        this.role = role;
    }

    /**
     * Set the alias, or null to clear it. The value is validated by the service
     * before it reaches here: an alias outside the six is 400 Bad Request, and a
     * second actor with the same alias in one project is 409 Conflict.
     */
    public void setRoleAlias(String roleAlias) {
        this.roleAlias = roleAlias;
    }

    /**
     * Set the id. Used mainly for testing and entity comparison.
     */
    public void setId(Long id) {
        this.id = id;
    }

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        // Defensive default: the DB column carries DEFAULT 'viewer'. Keep the
        // Java side consistent so an entity built directly (tests, seeders)
        // cannot bypass the column default.
        if (role == null || role.isBlank()) {
            role = ROLE_VIEWER;
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        ProjectActor that = (ProjectActor) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }

    @Override
    public String toString() {
        return "ProjectActor{" +
                "id=" + id +
                ", projectId=" + projectId +
                ", actorId=" + actorId +
                ", role='" + role + '\'' +
                ", roleAlias='" + roleAlias + '\'' +
                '}';
    }
}
