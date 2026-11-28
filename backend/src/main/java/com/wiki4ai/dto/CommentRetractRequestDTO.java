package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of {@code POST /api/v1/work-items/{id}/comments/{commentId}/retract}
 * (WIKI4AI-217): the reason the comment is withdrawn.
 * <p>
 * One field, and it is required: a retraction without a reason is the exact confusion
 * the card exists to end — readers must learn WHY a statement was withdrawn, not just
 * that it was. Blank or missing is 400, decided in
 * {@code WorkItemCommentService.retract}. There is deliberately no actor field: who
 * retracts comes from the credential, never from the body — the same rule that keeps
 * {@code authorActorId} out of the comment request DTO.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Dôvod stiahnutia komentára (WIKI4AI-217)")
public class CommentRetractRequestDTO {

    @Schema(description = "Prečo je komentár stiahnutý; povinný, neprázdny", requiredMode = Schema.RequiredMode.REQUIRED)
    private String reason;
}
