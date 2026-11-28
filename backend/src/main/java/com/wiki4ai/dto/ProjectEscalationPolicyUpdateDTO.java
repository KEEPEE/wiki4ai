package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Request body for editing a project's escalation policy (WIKI4AI-228).
 * <p>
 * PATCH semantics: a field left out is left alone. There is deliberately **no**
 * {@code directorActorId} field — the director is assigned by giving an actor the
 * {@code director} role alias, so that changing the director is one operation
 * (a role-alias reassignment) instead of two writes that can disagree.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProjectEscalationPolicyUpdateDTO {

    /** Full replacement list of reserved categories; null means "leave alone". */
    private List<String> reservedCategories;

    /** New mandate text; null means "leave alone", empty string clears it. */
    private String mandate;

    /**
     * WIKI4AI-238: per-project escalation budget N, in minutes, for the director →
     * owner stage of an undecided {@code approval_request}. Null means "leave
     * alone"; a value must be positive. There is no way to unset a set value back
     * to the configured default through a null — PATCH semantics read null as
     * "absent" everywhere in this API, and inventing a second meaning here would
     * make every other caller's null a footgun.
     */
    private Integer approvalEscalationMinutes;

    /**
     * WIKI4AI-238: new automatic approval policy; null means "leave alone", empty
     * string clears it. Validated against {@code AutoApprovalPolicyGrammar} — a
     * malformed rule is a 400, never a silently inert policy.
     */
    private String autoApprovalPolicy;
}
