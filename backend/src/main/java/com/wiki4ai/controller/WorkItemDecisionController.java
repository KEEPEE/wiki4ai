package com.wiki4ai.controller;

import com.wiki4ai.dto.WorkItemCommentDTO;
import com.wiki4ai.service.WorkItemCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The decision register of WIKI4AI-229: one read endpoint,
 * {@code GET /api/v1/work-items/{id}/decisions} — the card's „čo platí dnes“.
 *
 * <h2>Why a controller of its own</h2>
 * The write path does not move: a decision is still an ordinary append-only
 * {@code kind=decision} comment, posted through {@code POST .../comments}, and the
 * register's „nahrádza“ is the additive payload key {@code supersedes_decision_id}
 * enforced in {@code WorkItemCommentService} — the same convention WIKI4AI-243
 * established for {@code supersedes_comment_id} and WIKI4AI-217 for
 * {@code retracts_comment_id}. Only the read is new, and it lives here rather than as
 * a third method on {@code WorkItemCommentController} because that class is pinned by
 * the WIKI4AI-148 guard test to exactly its three methods; a new route belongs to a
 * new class the way {@code WorkItemEventsController} and
 * {@code WorkItemCommentController} themselves are new classes. The routes do not
 * collide — Spring picks the more specific path — and SecurityConfig needs no change:
 * the endpoint falls under {@code anyRequest().authenticated()} like everything else.
 *
 * <h2>Additive, structurally (D-85)</h2>
 * No existing response changes shape. The two derived fields
 * ({@code decisionStatus}, {@code supersededByDecision}) are set only by this
 * endpoint; {@code GET .../comments} never populates them, and the DTO's
 * {@code NON_NULL} inclusion keeps them out of every other read's JSON. The response
 * here is the same {@code Page} envelope the comments endpoint already uses.
 *
 * <h2>GET only</h2>
 * One {@code @GetMapping} and nothing else: the register is a view over the
 * append-only comment stream, and every write stays where it was.
 */
@RestController
@RequestMapping("/api/v1/work-items")
@RequiredArgsConstructor
@Tag(name = "Decision register", description = "Register rozhodnutí work itemu: čo platí dnes (WIKI4AI-229)")
public class WorkItemDecisionController {

    private final WorkItemCommentService workItemCommentService;

    /** Same convention as every other controller here. */
    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Register rozhodnutí work itemu", description =
            "Rozhodnutia (komentáre kind=decision) jedného work itemu, chronologicky, s odvodeným "
                    + "stavom: decisionStatus=current (platí dnes) alebo superseded (nahradené), "
                    + "pri nahradenom aj supersededByDecision=id nástupcu. "
                    + "Zrušené rozhodnutia (retract, WIKI4AI-217) v feede nie sú — zostávajú "
                    + "v audite komentárov. Parameter current=true zúži len na platné dnes "
                    + "(reťazenie A→B→C vráti práve C); neplatná hodnota → 400. "
                    + "Stránkovanie a prístupové pravidlá (cudzí súkromný projekt → 404, cudzí "
                    + "public → 403) sú rovnaké ako GET komentárov.")
    @ApiResponse(responseCode = "200", description = "Rozhodnutia načítané")
    @ApiResponse(responseCode = "400", description = "Neplatná hodnota parametra current")
    @ApiResponse(responseCode = "403", description = "Item je vo verejnom projekte, v ktorom nemáš rolu")
    @ApiResponse(responseCode = "404", description = "Work item neexistuje alebo je v cudzom súkromnom projekte")
    @GetMapping("/{id}/decisions")
    public ResponseEntity<Page<WorkItemCommentDTO>> listDecisions(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Parameter(description = "Číslo stránky (0-indexed, default 0)")
            @RequestParam(required = false, defaultValue = "0") int page,
            @Parameter(description = "Veľkosť stránky (default 50, max 100)")
            @RequestParam(required = false, defaultValue = "50") int size,
            @Parameter(description = "true = len rozhodnutia, čo platia dnes (vynechá aj nahradené). "
                    + "false/absent = všetky nezrušené. Neplatná hodnota → 400.")
            @RequestParam(required = false) String current) {

        return ResponseEntity.ok(workItemCommentService.listDecisions(id, current, page, size,
                getCurrentUsername()));
    }
}
