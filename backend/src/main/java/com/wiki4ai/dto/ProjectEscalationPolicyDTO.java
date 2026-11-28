package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/**
 * A project's escalation policy (WIKI4AI-228, D-97): which categories are
 * reserved for the owner, what the project's director may decide, and which
 * actor currently holds the director alias.
 * <p>
 * {@code directorActorId} is **reported, not writable** through this resource.
 * The director is whoever holds the {@code director} role alias; the id here is a
 * mirror of that assignment, written by the same call that writes the alias.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProjectEscalationPolicyDTO {

    private Long projectId;

    /** Who the {@code director} role alias currently names, or null when nobody. */
    private Long directorActorId;

    /** Categories reserved for the owner — an escalation must come to the owner. */
    private List<String> reservedCategories;

    /** What the director may decide on the owner's behalf. Free text. */
    private String mandate;

    /**
     * WIKI4AI-238: the per-project escalation budget N in minutes for the
     * director → owner stage of an undecided {@code approval_request}, exactly as
     * stored — null when the project sets no per-project value and the configured
     * default decides.
     */
    private Integer approvalEscalationMinutes;

    /**
     * WIKI4AI-238: the budget this project actually escalates with — the per-project
     * value when it has one, the configured default
     * ({@code wiki4ai.escalation.approval-minutes}) otherwise. Reported so a reader
     * sees the number in force without knowing the default.
     */
    private Integer effectiveApprovalEscalationMinutes;

    /**
     * WIKI4AI-238: the project's automatic approval policy (V49) — a comma-separated
     * list of {@code allow:<glob>} / {@code deny:<glob>} rules matched against an
     * approval request's command, first match wins. Null means no policy: every
     * request waits for a human decider, exactly as before the column existed.
     */
    private String autoApprovalPolicy;

    private LocalDateTime updatedAt;

    /**
     * WIKI4AI-221: the same instant as {@code updatedAt} with an explicit zone —
     * ISO 8601 with {@code Z}. It sits **next to** the naive field instead of
     * replacing it (D-85 forbids changing an existing field), and the project-wide
     * guard test {@code DtoTimeZoneGuardTests} refuses a response DTO whose naive
     * timestamp has no such twin. That guard is what caught this: it found the
     * missing twin before I had a REST surface to be wrong on.
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getUpdatedAtUtc() {
        return Times.utc(this.updatedAt);
    }
}
