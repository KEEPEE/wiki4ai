package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * JPA Entity representing a project's escalation policy (WIKI4AI-228, D-97).
 * <p>
 * One row per project, keyed by {@code projectId} — the primary key <em>is</em> the
 * project id, so a project cannot have two policies and there is no surrogate id to
 * leak into the API. {@code ON DELETE CASCADE} on the FK (V31) means deleting the
 * project deletes its policy with it.
 * <p>
 * <h2>What this table is, and what it deliberately is not</h2>
 * A question must reach the <em>director</em>, and only questions in a category
 * reserved to the owner may reach the <em>owner</em>. Which categories those are, and
 * what the director's mandate covers, are the project's business, not the agent's
 * code: Jira WIKI4AI-228 requires them to be editable in the wiki. They are therefore
 * stored here as data and edited through the API — never read from a constant.
 * <p>
 * The <b>source of truth for who the director is</b> is the actor's role alias
 * ({@link ProjectActor#getRoleAlias()}), not {@code directorActorId}. This field
 * mirrors that assignment so that readers of the policy see the answer without
 * scanning the actor rows, and it is written by the same service call that sets the
 * alias — one door, one transaction, so the two can never disagree. If they ever do,
 * the alias wins; that precedence is asserted by a test, not declared here.
 * <p>
 * {@code reservedCategories} is a JSON array of category tokens in a TEXT column,
 * the same storage shape as {@code work_item_comments.payload} (V23): the tokens are
 * compared as whole array elements, never by pattern-matching the raw text.
 * <p>
 * Timestamps use {@link LocalDateTime} against a {@code TIMESTAMP} column (V31),
 * matching every other table in this schema: the postgres profile runs with
 * {@code spring.jpa.hibernate.ddl-auto=validate} and a TIMESTAMPTZ column behind a
 * LocalDateTime field stops the backend at startup.
 */
@Entity
@Table(name = "project_escalation_policy")
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
public class ProjectEscalationPolicy {

    /** The JSON array stored when a project has no explicit reservation yet. */
    public static final String EMPTY_CATEGORIES = "[]";

    @Id
    @Column(name = "project_id")
    private Long projectId;

    /**
     * Mirror of the actor currently holding the {@code director} alias in this
     * project, or null when no actor does. Written only together with the alias.
     */
    @Column(name = "director_actor_id")
    private Long directorActorId;

    /** JSON array of category tokens reserved to the owner. Never null. */
    @Column(name = "reserved_categories", nullable = false, columnDefinition = "TEXT")
    private String reservedCategories;

    /** Free text describing what the director may decide. Nullable. */
    @Column(name = "mandate", columnDefinition = "TEXT")
    private String mandate;

    /**
     * WIKI4AI-238: the per-project escalation budget N, in minutes, for the
     * director → owner stage of an undecided {@code approval_request}. Null means
     * "no per-project value" — the configured default
     * ({@code wiki4ai.escalation.approval-minutes}) decides. V48; the value is
     * validated positive at the API door, the column CHECK repeats it in the schema.
     */
    @Column(name = "approval_escalation_minutes")
    private Integer approvalEscalationMinutes;

    /**
     * WIKI4AI-238: the project's automatic decision policy for approval requests
     * (V49). A comma-separated list of {@code allow:<glob>} / {@code deny:<glob>}
     * rules matched against the {@code command} of an {@code approval_request}
     * comment, first match wins. Null means no policy: every request stays with a
     * human decider, exactly as before the column existed (D-85). The grammar and
     * the evaluation live in {@code AutoApprovalPolicyGrammar} and
     * {@code AutoApprovalPolicyService}; the column is validated on write so a
     * malformed policy is refused (400) rather than silently inert.
     */
    @Column(name = "auto_approval_policy", length = 255)
    private String autoApprovalPolicy;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public void setDirectorActorId(Long directorActorId) {
        this.directorActorId = directorActorId;
    }

    public void setReservedCategories(String reservedCategories) {
        this.reservedCategories =
                (reservedCategories == null || reservedCategories.isBlank())
                        ? EMPTY_CATEGORIES
                        : reservedCategories;
    }

    public void setMandate(String mandate) {
        this.mandate = mandate;
    }

    public void setApprovalEscalationMinutes(Integer approvalEscalationMinutes) {
        this.approvalEscalationMinutes = approvalEscalationMinutes;
    }

    public void setAutoApprovalPolicy(String autoApprovalPolicy) {
        this.autoApprovalPolicy = autoApprovalPolicy;
    }

    @PrePersist
    @PreUpdate
    protected void onTouch() {
        if (reservedCategories == null || reservedCategories.isBlank()) {
            reservedCategories = EMPTY_CATEGORIES;
        }
        updatedAt = LocalDateTime.now();
    }

    @Override
    public String toString() {
        return "ProjectEscalationPolicy{"
                + "projectId=" + projectId
                + ", directorActorId=" + directorActorId
                + ", reservedCategories='" + reservedCategories + '\''
                + ", mandate=" + (mandate == null ? "null" : "'" + mandate.length() + " chars'")
                + '}';
    }
}
