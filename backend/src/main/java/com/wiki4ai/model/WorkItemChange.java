package com.wiki4ai.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * JPA entity of one change (MR/PR) attached to a work item (WIKI4AI-230, migration V30).
 *
 * <h2>What the row means</h2>
 * One row is one change in one VCS project: {@code (provider, projectRef, iid)} is the
 * natural key and is UNIQUE in V30. The work item's {@code changes[]} is not stored —
 * it is assembled from these rows. That ordering matters: the card's acceptance is
 * "2 MR, CI zelené, review OK → pripravené na merge v poradí !6 → !7", and a count of
 * changes is only trustworthy if re-polling the same MR updates a row instead of adding
 * one. An adapter therefore upserts on the natural key.
 *
 * <h2>Who writes what</h2>
 * The identity columns ({@code provider}, {@code projectRef}, {@code iid},
 * {@code workItemId}, {@code branch}, {@code targetBranch}, {@code url}) have no setter:
 * they are fixed when the change is attached, and changing them would silently re-point
 * a review verdict at a different merge request. The mirrored columns
 * ({@code state}, {@code ciStatus}, {@code hasConflicts}, {@code behindMain}) are the
 * adapter's job and are the only ones that move. Nothing in this entity decides whether
 * a change may be merged — that is a derived answer over these columns plus the
 * {@code review} verdicts, computed in the service where all of it is visible.
 *
 * <h2>Why provider/state/ciStatus are not CHECK constraints</h2>
 * The card says further providers arrive as plugins. A CHECK pinning the vocabulary to
 * {@code gitlab|github} would make the next adapter a migration instead of a plugin, so
 * the vocabulary lives here as documentation and is validated in the service, where an
 * unknown value is a readable error rather than a constraint violation. The two columns
 * whose range is a genuine invariant do have CHECKs, mirrored from V30 so the H2 test
 * schema enforces them too (Flyway is off on H2 — same arrangement as V25).
 *
 * <h2>Stacked changes</h2>
 * {@code dependsOnChangeId} points at the change that must merge first, so the order
 * {@code !6 → !7} is data. The DB rejects only self-dependency; longer cycles are
 * rejected in the service, which sees the whole chain. A recursive DB check would run on
 * every write to protect an invariant the service already owns.
 *
 * <h2>Time columns</h2>
 * {@link LocalDateTime} for {@code createdAt} and {@code updatedAt} — {@code TIMESTAMP}
 * without a time zone in V30 (SPEC rule 11b), no {@code Instant}. The wire twins
 * ({@code createdAtUtc} and friends) belong to the response DTO, not to this entity;
 * {@code DtoTimeZoneGuardTests} scans the DTO package and will demand them there.
 */
@Entity
@Table(name = "work_item_changes",
        // The natural key of V30, mirrored here. Hibernate builds the H2 test schema
        // from the entities (Flyway is off on H2), so a UNIQUE that lived only in the
        // migration would be unenforceable in every test of this class — measured, not
        // assumed: the first run of WorkItemChangeTests inserted the same MR twice and
        // nothing complained. Same reasoning as the mirrored CHECKs of V25.
        uniqueConstraints = @UniqueConstraint(
                name = "uq_wic_provider_project_iid",
                columnNames = {"provider", "project_ref", "iid"}))
@Getter
@NoArgsConstructor
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
@Check(name = "chk_wic_behind_nonneg", constraints = "behind_main >= 0")
@Check(name = "chk_wic_no_self_dependency",
        constraints = "depends_on_change_id IS NULL OR depends_on_change_id <> id")
public class WorkItemChange {

    /** Provider of GitLab merge requests. Lowercase is the stored spelling. */
    public static final String PROVIDER_GITLAB = "gitlab";
    /** Provider of GitHub pull requests. */
    public static final String PROVIDER_GITHUB = "github";

    /** Default target branch; the workflow assumes trunk-based main. */
    public static final String DEFAULT_TARGET_BRANCH = "main";

    /** Vocabulary of {@link #state}. Not a CHECK — see the class comment. */
    public static final String STATE_OPENED = "opened";
    public static final String STATE_MERGED = "merged";
    public static final String STATE_CLOSED = "closed";

    /**
     * Vocabulary of {@link #ciStatus}. {@code unknown} is the initial value on purpose:
     * "no pipeline has been seen yet" is a different fact from "the pipeline failed",
     * and conflating them is how a green board lies.
     */
    public static final String CI_UNKNOWN = "unknown";
    public static final String CI_RUNNING = "running";
    public static final String CI_SUCCESS = "success";
    public static final String CI_FAILED = "failed";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Owning work item. {@code ON DELETE CASCADE} in V30. */
    @Column(name = "work_item_id", nullable = false)
    private Long workItemId;

    /** {@code gitlab} or {@code github}; extensible by plugin, so not a CHECK. */
    @Column(name = "provider", nullable = false, length = 32)
    private String provider;

    /**
     * Project inside the provider, as the adapter reports it — a path
     * ({@code services/wiki4ai}) or a numeric id kept as text. Both spellings are real
     * in GitLab (URL vs API) and losing one breaks the link the human clicks.
     */
    @Column(name = "project_ref", nullable = false, length = 128)
    private String projectRef;

    /** MR/PR number inside the project ({@code !6}, {@code #123}). */
    @Column(name = "iid", nullable = false)
    private Long iid;

    @Column(name = "url", length = 512)
    private String url;

    @Column(name = "branch", length = 128)
    private String branch;

    @Column(name = "target_branch", nullable = false, length = 128)
    private String targetBranch;

    @Column(name = "state", nullable = false, length = 32)
    private String state;

    @Column(name = "ci_status", nullable = false, length = 32)
    private String ciStatus;

    @Column(name = "has_conflicts", nullable = false)
    private boolean hasConflicts;

    /** Commits the change is behind its target branch. Never negative (CHECK). */
    @Column(name = "behind_main", nullable = false)
    private int behindMain;

    /** The change that must merge first. {@code ON DELETE SET NULL} in V30. */
    @Column(name = "depends_on_change_id")
    private Long dependsOnChangeId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
        if (targetBranch == null) {
            targetBranch = DEFAULT_TARGET_BRANCH;
        }
        if (state == null) {
            state = STATE_OPENED;
        }
        if (ciStatus == null) {
            ciStatus = CI_UNKNOWN;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    /**
     * The adapter's answer to "what does the provider say now". Only the mirrored
     * columns move; the identity of the change cannot be rewritten by a poll.
     */
    public void mirrorState(String newState, String newCiStatus, boolean newHasConflicts, int newBehindMain) {
        if (newBehindMain < 0) {
            throw new IllegalArgumentException(
                    "behind_main nesmie byť záporné (zmena " + provider + "!" + iid + "): " + newBehindMain);
        }
        this.state = newState;
        this.ciStatus = newCiStatus;
        this.hasConflicts = newHasConflicts;
        this.behindMain = newBehindMain;
    }

    /**
     * Points this change at the change that must merge first; {@code null} clears the
     * dependency. Self-dependency is rejected here so the caller reads a sentence
     * instead of a constraint name. The CHECK from V30 (mirrored by {@code @Check})
     * stays as the backstop for any write that does not come through this method —
     * longer cycles are not checked here, because one row cannot see the chain.
     */
    public void dependsOn(Long otherChangeId) {
        if (otherChangeId != null && otherChangeId.equals(this.id)) {
            throw new IllegalArgumentException(
                    "zmena nemôže závisieť sama od seba: " + naturalKey());
        }
        this.dependsOnChangeId = otherChangeId;
    }

    /** Natural key of the row, used by the adapter's upsert. */
    public String naturalKey() {
        return provider + ":" + projectRef + "!" + iid;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof WorkItemChange other)) {
            return false;
        }
        if (id == null) {
            return this == other;
        }
        return id.equals(other.id);
    }

    @Override
    public int hashCode() {
        return id == null ? System.identityHashCode(this) : Objects.hash(id);
    }
}
