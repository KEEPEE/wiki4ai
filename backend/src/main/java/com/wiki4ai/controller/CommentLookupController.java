package com.wiki4ai.controller;

import com.wiki4ai.dto.WorkItemCommentDTO;
import com.wiki4ai.service.WorkItemCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The flat comment read of WIKI4AI-263: {@code GET /api/v1/comments/{id}}.
 *
 * <h2>Why a controller of its own</h2>
 * The nested read of a comment lives on {@code WorkItemCommentController}
 * ({@code /api/v1/work-items/{id}/comments/{commentId}}, WIKI4AI-248), and that class is
 * pinned by the WIKI4AI-148 guard test to <b>exactly three methods</b> — the guard is the
 * assertion that no PUT/PATCH/DELETE crept onto the immutable resource. A fourth method
 * there would fail that guard for a reason it was never meant to cover. A route under a
 * new path segment ({@code /api/v1/comments}) is also a different resource address, which
 * is what it is: the comment id is globally unique, and this endpoint addresses a comment
 * by its own key rather than through its parent.
 *
 * <h2>Why the route is not a collision</h2>
 * No other controller maps {@code /api/v1/comments}. Spring resolves
 * {@code /api/v1/work-items/...} and {@code /api/v1/comments/...} as separate trees, and
 * SecurityConfig's {@code anyRequest().authenticated()} covers the new one without a
 * change.
 *
 * <h2>One read, and it authorizes nothing of its own</h2>
 * Exactly one method — a GET. There is no POST here: writing a comment has always
 * required an item to attach it to, and that door stays nested where it is. The access
 * rule (foreign private project → 404, foreign public → 403, and the 404 of "no such
 * comment" indistinguishable from "a comment behind an item you cannot see") is decided
 * in {@code WorkItemCommentService.getById} and translated by
 * {@code GlobalExceptionHandler} — the controller only names the route.
 */
@RestController
@RequestMapping("/api/v1/comments")
@RequiredArgsConstructor
@Tag(name = "Comments by id", description = "Čítanie jedného komentára podľa globálneho id (WIKI4AI-263)")
public class CommentLookupController {

    private final WorkItemCommentService workItemCommentService;

    /** The same SecurityContext convention every other controller here uses. */
    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Jeden komentár podľa id", description =
            "WIKI4AI-263: čítanie komentára ROVNO priamo podľa jeho id, bez work itemu v ceste. "
                    + "Id komentára je globálne unikátne — agent, ktorý ho drží z inboxu, zo "
                    + "supersededBy, z decisionCommentId alebo z citácie '#<id>' v texte, ho má "
                    + "prečítať bez toho, aby hádal work item (hnízdený GET vráti 404 pri zlom "
                    + "odhade). Vráti TEN ISTÝ WorkItemCommentDTO ako nested čítanie WIKI4AI-248 "
                    + "— celé body, celý payload, odvodené polia. Prístup je práve prístup ku "
                    + "komentárom itemu, na ktorom komentár žije: cudzí súkromný projekt → 404, "
                    + "cudzí public projekt → 403. Neexistujúce id a id za neviditeľným itemom "
                    + "odpovedajú ROVNAKOU vetou — toto API nie je oracle na existenciu cudzích "
                    + "komentárov.")
    @ApiResponse(responseCode = "200", description = "Komentár načítaný celý")
    @ApiResponse(responseCode = "403", description = "Item komentára je vo verejnom projekte, v ktorom nemáš rolu")
    @ApiResponse(responseCode = "404", description =
            "Komentár neexistuje, alebo je na iteme, ktorý nevidíš (cudzí súkromný projekt) — rovnaká veta v oboch prípadoch")
    @GetMapping("/{id}")
    public ResponseEntity<WorkItemCommentDTO> getCommentById(
            @Parameter(description = "ID komentára (globálne unikátne)") @PathVariable Long id) {

        return ResponseEntity.ok(workItemCommentService.getById(id, getCurrentUsername()));
    }
}
