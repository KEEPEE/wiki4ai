package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of {@code POST /api/v1/work-items/{id}/approvals/{requestId}/decision}
 * (WIKI4AI-240): the Approve/Deny verdict and its reason.
 * <p>
 * Two fields, both required. {@code decision} is {@code approve} or {@code deny} —
 * enumerated, because the derived status of the request filters on it. {@code reason}
 * is the reason the verdict reached, stored as the decision's {@code why}: an audit
 * that says only that somebody pressed a button is not an audit. Values are validated
 * in {@code WorkItemCommentService.decideApproval} (400 on anything else). There is
 * deliberately no actor field: who decides comes from the credential — the same rule
 * that keeps {@code authorActorId} out of the comment request DTO, and here it is the
 * whole point, because the decider's identity <b>is</b> the acceptance criterion.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Rozhodnutie Approve/Deny o žiadosti na zmenu hostiteľa (WIKI4AI-240)")
public class ApprovalDecisionRequestDTO {

    @Schema(description = "approve | deny", requiredMode = Schema.RequiredMode.REQUIRED)
    private String decision;

    @Schema(description = "Prečo; povinné, neprázdne — uložené ako 'why' rozhodnutia",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private String reason;
}
