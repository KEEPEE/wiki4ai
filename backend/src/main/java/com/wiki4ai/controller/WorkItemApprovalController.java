package com.wiki4ai.controller;

import com.wiki4ai.dto.ApprovalDecisionRequestDTO;
import com.wiki4ai.dto.WorkItemCommentDTO;
import com.wiki4ai.service.WorkItemCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Approve/Deny door of WIKI4AI-240: one route,
 * {@code POST /api/v1/work-items/{id}/approvals/{requestId}/decision}.
 *
 * <h2>Why a controller of its own</h2>
 * {@code WorkItemCommentController} is pinned by the WIKI4AI-148 guard test to exactly
 * its three methods, so a new write route belongs to a new class the way
 * {@code WorkItemDecisionController} (WIKI4AI-229) did. The write itself lives in
 * {@code WorkItemCommentService.decideApproval} — the decision is a comment append,
 * and the comment service is the door that appends comments.
 *
 * <h2>POST, never PUT/PATCH/DELETE (WIKI4AI-148 guard)</h2>
 * Approving is not editing the request: the request row is immutable and the decision
 * is a new append-only {@code decision} comment keyed to it by the payload key
 * {@code approval_request_comment_id}. A PUT would rewrite an audit record; this route
 * appends one. The WIKI4AI-217 retract route set the precedent for a decision-style
 * POST on a comment path segment.
 *
 * <h2>What the response is</h2>
 * The <b>request's</b> DTO annotated with the derived {@code approvalStatus},
 * {@code decisionCommentId} and {@code decisionReason} — the same shape the retract
 * door returns (the target's view, annotated). The decision comment itself is readable
 * through {@code GET .../comments} and through the decision register
 * ({@code GET .../decisions}, WIKI4AI-229), which is where the card's acceptance
 * ("viditeľné v registri rozhodnutí") looks.
 */
@RestController
@RequestMapping("/api/v1/work-items")
@RequiredArgsConstructor
@Tag(name = "Host change approvals",
        description = "Approve/Deny rozhodnutie o žiadosti na zmenu hostiteľa (WIKI4AI-240)")
public class WorkItemApprovalController {

    private final WorkItemCommentService workItemCommentService;

    /** Same convention as every other controller here. */
    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Schváliť alebo zamietnuť žiadosť o zmenu na hostovi", description =
            "Rozhodnutie (approve | deny) o komentári kind=approval_request. Rozhodnúť môže len "
                    + "human actor a nie autor žiadosti — agent si hostovu zmenu neschvaľuje sám. "
                    + "Rozhodnutie je append-only decision komentár s payload kľúčmi "
                    + "approval_request_comment_id a approval_outcome; žiadosť sa nemení (komentáre "
                    + "sú nemenné, WIKI4AI-148) a jej approvalStatus sa odvodzuje pri čítaní. "
                    + "Opakovaný pokus o rozhodnutie nepíše druhý auditný záznam — idempotentne "
                    + "vráti súčasný pohľad na žiadosť. Rozhodnutie je viditeľné v registri "
                    + "rozhodnutí (GET .../decisions, WIKI4AI-229) a agentovi príde do inboxu "
                    + "existujúcim comment streamom.")
    @ApiResponse(responseCode = "200", description = "Rozhodnutie zaznamenané (alebo existujúce — idempotentný opakovaný pokus)")
    @ApiResponse(responseCode = "400", description = "Chýbajúce/neplatné 'decision' alebo prázdne 'reason'")
    @ApiResponse(responseCode = "403", description = "Credential menuje agenta (nie human), rozhodujúci je autorom žiadosti, alebo verejný projekt bez roly")
    @ApiResponse(responseCode = "404", description = "Žiadosť neexistuje na tomto iteme, alebo je cudzí súkromný projekt")
    @PostMapping("/{id}/approvals/{requestId}/decision")
    public ResponseEntity<WorkItemCommentDTO> decide(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Parameter(description = "ID approval_request komentára, o ktorom sa rozhoduje")
            @PathVariable Long requestId,
            @RequestBody ApprovalDecisionRequestDTO body) {

        return ResponseEntity.ok(workItemCommentService.decideApproval(
                id, requestId,
                body == null ? null : body.getDecision(),
                body == null ? null : body.getReason(),
                getCurrentUsername()));
    }
}
