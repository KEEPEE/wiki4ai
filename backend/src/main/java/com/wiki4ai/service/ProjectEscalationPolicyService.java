package com.wiki4ai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ProjectEscalationPolicyDTO;
import com.wiki4ai.dto.ProjectEscalationPolicyUpdateDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.ProjectEscalationPolicy;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectEscalationPolicyRepository;
import com.wiki4ai.util.AutoApprovalPolicyGrammar;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Reading and editing a project's escalation policy (WIKI4AI-228, D-97).
 * <p>
 * D-97 settled the shape: escalation is <b>a property of the project</b>, not a
 * role. Which categories are reserved for the owner, and what the director may
 * decide, are therefore data in {@code project_escalation_policy} — editable
 * through the API, not constants an agent has to be redeployed to change.
 * <p>
 * <b>The director is not writable here.</b> This resource reports who the
 * {@code director} role alias names, and refuses a caller who tries to set the
 * id directly. That is the reconciliation of two sentences that could otherwise
 * both be obeyed and still disagree: D-97 puts {@code directorActorId} in the
 * policy, the acceptance test says changing the director is a role-alias
 * reassignment. One door writes the alias and mirrors the id in the same
 * transaction; this door only reads. Where the alias and the mirror disagree,
 * <b>the alias wins</b> — see {@link #effectiveDirector}.
 * <p>
 * Access follows {@link ProjectActorService} through its package-private doors,
 * deliberately: the visibility rule (someone else's private project is 404) and
 * the project-admin rule each need exactly one implementation, or they drift the
 * way the comment-kind vocabulary drifts between Java and the MCP server.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ProjectEscalationPolicyService {

    /** Mandate is prose, but prose still needs a bound: it is stored in TEXT. */
    static final int MANDATE_MAX_CHARS = 2000;
    private static final int CATEGORY_MAX_CHARS = 64;
    private static final int CATEGORY_MAX_COUNT = 50;

    /**
     * WIKI4AI-238: ceiling for the per-project approval escalation budget. A week
     * — beyond it the "budget" is indistinguishable from "never", and the card's
     * whole point is that nothing waits forever.
     */
    static final int APPROVAL_MINUTES_MAX = 7 * 24 * 60;

    /**
     * WIKI4AI-238: the configured default N, used when a project sets no
     * per-project value. Same shape as {@code wiki4ai.presence.stale-minutes}:
     * configuration, not a domain constant.
     */
    @org.springframework.beans.factory.annotation.Value("${wiki4ai.escalation.approval-minutes:30}")
    private int defaultApprovalEscalationMinutes;

    private final ProjectEscalationPolicyRepository policyRepository;
    private final ProjectActorRepository projectActorRepository;
    private final ProjectActorService projectActorService;
    private final ObjectMapper objectMapper;

    /**
     * The policy as the project sees it. Unknown or invisible project is 404.
     * A project with no row yet reads as the defaults (no reserved categories,
     * no mandate) — reading does not create a row, so a GET has no side effect.
     */
    public ProjectEscalationPolicyDTO getPolicy(Long projectId, String username) {
        Project project = projectActorService.requireVisibleProject(projectId, username);
        ProjectEscalationPolicy policy = policyRepository.findById(project.getId()).orElse(null);
        return toDTO(project.getId(), policy);
    }

    /**
     * Edit the reserved categories and the mandate. Requires the project's admin
     * role. PATCH semantics: a null field is left alone.
     * <p>
     * 400 for a blank or over-long category, for a duplicate category, for more
     * than {@value #CATEGORY_MAX_COUNT} categories, and for a mandate longer than
     * {@value #MANDATE_MAX_CHARS} characters.
     */
    @Transactional
    public ProjectEscalationPolicyDTO updatePolicy(Long projectId,
                                                   ProjectEscalationPolicyUpdateDTO dto,
                                                   String username) {
        Project project = projectActorService.requireVisibleProjectForAdmin(
                projectId, username, "change the escalation policy of");

        if (dto == null) {
            throw new BadRequestException("A body with 'reservedCategories', 'mandate' "
                    + "and/or 'autoApprovalPolicy' is required");
        }

        ProjectEscalationPolicy policy = policyRepository.findById(project.getId())
                .orElseGet(() -> ProjectEscalationPolicy.builder().projectId(project.getId()).build());

        if (dto.getReservedCategories() != null) {
            policy.setReservedCategories(toCategoriesJson(dto.getReservedCategories()));
        }
        if (dto.getMandate() != null) {
            String mandate = dto.getMandate().trim();
            if (mandate.length() > MANDATE_MAX_CHARS) {
                throw new BadRequestException("Mandate is " + mandate.length()
                        + " characters, the limit is " + MANDATE_MAX_CHARS
                        + " — the mandate is read by agents on every escalation, so it has to stay short");
            }
            policy.setMandate(mandate.isEmpty() ? null : mandate);
        }
        if (dto.getAutoApprovalPolicy() != null) {
            // WIKI4AI-238: the policy is validated HERE, at the write door, so a
            // malformed rule is a 400 with the offending token quoted — never a
            // policy that silently matches nothing (the 220 lesson: a grammar that
            // accepts garbage produces silence, and silence is what the 238 incident
            // was about). Empty string clears the policy back to null = human-only.
            String candidate = dto.getAutoApprovalPolicy().trim();
            try {
                AutoApprovalPolicyGrammar.parse(candidate); // length + rule shape
                policy.setAutoApprovalPolicy(candidate.isEmpty() ? null : candidate);
            } catch (IllegalArgumentException e) {
                throw new BadRequestException(e.getMessage(), "autoApprovalPolicy");
            }
        }

        // WIKI4AI-238: PATCH semantics like every other field — null leaves the
        // budget alone. A set value must be a positive number of minutes inside the
        // week ceiling; the column CHECK (V47) repeats the bound in the schema.
        if (dto.getApprovalEscalationMinutes() != null) {
            int minutes = dto.getApprovalEscalationMinutes();
            if (minutes <= 0 || minutes > APPROVAL_MINUTES_MAX) {
                throw new BadRequestException("'approvalEscalationMinutes' must be between 1 and "
                        + APPROVAL_MINUTES_MAX + " (a week); got " + minutes
                        + " — a budget outside this range is indistinguishable from never escalating");
            }
            policy.setApprovalEscalationMinutes(minutes);
        }

        // The entity's @Id is the project id, assigned by hand, so Spring Data sees
        // a non-null id and MERGES instead of persisting. @PrePersist then applies to
        // the managed copy, not to the instance I built — returning my instance would
        // report updatedAt as null right after a successful write. Returning what
        // save() gave back is what makes the API tell the truth.
        ProjectEscalationPolicy saved = policyRepository.save(policy);
        return toDTO(project.getId(), saved);
    }

    // ── Who the director is ───────────────────────────────────────────────────

    /**
     * The actor the project treats as its director, with no HTTP caller involved
     * — the coordination layer (escalation routing) asks this.
     */
    public Long resolveDirector(Long projectId) {
        if (projectId == null) {
            return null;
        }
        return effectiveDirector(projectId, policyRepository.findById(projectId).orElse(null));
    }

    /**
     * Precedence, stated once so it can be tested once: the alias is the source
     * of truth, the policy's {@code directorActorId} is a mirror. If they
     * disagree, the alias answers — a stale mirror can neither appoint nor
     * unseat a director.
     */
    private Long effectiveDirector(Long projectId, ProjectEscalationPolicy policy) {
        Long fromAlias = projectActorRepository
                .findByProjectIdAndRoleAlias(projectId, ProjectActor.ALIAS_DIRECTOR)
                .map(ProjectActor::getActorId)
                .orElse(null);
        if (fromAlias != null) {
            return fromAlias;
        }
        return policy == null ? null : policy.getDirectorActorId();
    }

    // ── Validation and mapping ────────────────────────────────────────────────

    /**
     * Validate the category list and store it as JSON. Categories are compared
     * after trimming; the stored JSON is the trimmed list, so a value that reads
     * back is a value that was written.
     */
    private String toCategoriesJson(List<String> categories) {
        if (categories.isEmpty()) {
            return ProjectEscalationPolicy.EMPTY_CATEGORIES;
        }
        if (categories.size() > CATEGORY_MAX_COUNT) {
            throw new BadRequestException("Reserved categories: " + categories.size()
                    + " entries, the limit is " + CATEGORY_MAX_COUNT);
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String raw : categories) {
            if (raw == null || raw.isBlank()) {
                throw new BadRequestException("Reserved categories must be non-blank text;"
                        + " an empty entry reserves nothing and would swallow the escalation");
            }
            String value = raw.trim();
            if (value.length() > CATEGORY_MAX_CHARS) {
                throw new BadRequestException("Reserved category '" + value.substring(0, CATEGORY_MAX_CHARS)
                        + "…' is longer than " + CATEGORY_MAX_CHARS + " characters");
            }
            if (!seen.add(value)) {
                throw new BadRequestException("Duplicate reserved category '" + value + "'");
            }
        }
        try {
            return objectMapper.writeValueAsString(new ArrayList<>(seen));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("could not serialize reserved categories", e);
        }
    }

    private ProjectEscalationPolicyDTO toDTO(Long projectId, ProjectEscalationPolicy policy) {
        Integer budget = policy == null ? null : policy.getApprovalEscalationMinutes();
        return ProjectEscalationPolicyDTO.builder()
                .projectId(projectId)
                .directorActorId(effectiveDirector(projectId, policy))
                .reservedCategories(policy == null ? List.of() : parseCategories(policy.getReservedCategories()))
                .mandate(policy == null ? null : policy.getMandate())
                .approvalEscalationMinutes(budget)
                .effectiveApprovalEscalationMinutes(
                        budget == null ? defaultApprovalEscalationMinutes : budget)
                .autoApprovalPolicy(policy == null ? null : policy.getAutoApprovalPolicy())
                .updatedAt(policy == null ? null : policy.getUpdatedAt())
                .build();
    }

    private List<String> parseCategories(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() { });
        } catch (JsonProcessingException e) {
            // The service is the only writer and V31 seeds valid JSON, so a value
            // that does not parse is corruption. Saying so beats returning an
            // empty list and letting an escalation be routed as if nothing were
            // reserved.
            throw new IllegalStateException("reserved_categories in project "
                    + "policy is not a JSON array of strings: " + json, e);
        }
    }
}
