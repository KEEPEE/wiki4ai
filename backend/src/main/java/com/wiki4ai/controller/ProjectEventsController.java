package com.wiki4ai.controller;

import com.wiki4ai.dto.ProjectEventFeedResponseDTO;
import com.wiki4ai.service.ProjectEventFeedService;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The project event feed of WIKI4AI-222: {@code GET /api/v1/projects/{id}/events}.
 *
 * <h2>Complementary, not a replacement</h2>
 * The per-actor inbox (WIKI4AI-127) is untouched. This is the observer's view of
 * the whole project — the watchdog of the card reads one endpoint instead of
 * re-deriving state from every item and every comment.
 *
 * <h2>GET only — the WIKI4AI-148 guard</h2>
 * The feed has no marker to advance, so there is no POST half: a GET never moves
 * a cursor (the cursor is the caller's, returned verbatim), and there is nothing
 * else to write.
 *
 * <h2>{@code limit} bound as {@link Integer}</h2>
 * Same convention as {@code ActorInboxController}: a non-numeric value is
 * rejected by Spring's argument resolution and answered as a 400 naming
 * 'limit'; a number outside 1..50 is a 400 from the service, also naming it.
 */
@RestController
@RequestMapping("/api/v1/projects")
@RequiredArgsConstructor
@Tag(name = "Project event feed", description = "Projektovy feed udalosti s kurzorom (WIKI4AI-222)")
public class ProjectEventsController {

    private final ProjectEventFeedService projectEventFeedService;

    @Operation(summary = "Feed udalosti projektu", description = """
            Vsetky udalosti jedneho projektu v jednom chronologickom feede: z \
            work_item_events (created, status_changed, claimed, claim_released, \
            lease_extended, lease_expired, stale_claim_cleared, deleted, ci_finished, \
            review_requested) a z work_item_comments (comment, handoff, decision, ...). \
            Reap udalosti maju actora 'system/reaper' a aktora, ktoremu bol lease vzaty, \
            v subjectActorId/subjectActorHandle. Ulozene riadky sa tym nemenia. \
            Kurzor je opaque retazec, ktory klient len vrati — nesie jednu keyset \
            poziciu na prud; GET nikdy nic neposuva. limit: default 50, strop 50; \
            0, -1, 51 a ne-cislovna hodnota vratia 400 menujuci 'limit'.""")
    @ApiResponse(responseCode = "200", description = "Feed načítaný")
    @ApiResponse(responseCode = "400", description = "Neplatný cursor alebo limit mimo 1..50")
    @ApiResponse(responseCode = "403", description = "Projekt je verejný, ale nemám v ňom ani rolu viewer")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje alebo je súkromný cudzí")
    @GetMapping("/{projectId}/events")
    public ResponseEntity<ProjectEventFeedResponseDTO> getFeed(
            @Parameter(description = "ID projektu") @PathVariable Long projectId,
            @Parameter(description = "Opačný kurzor z predchádzajúcej stránky; prázdné = prvá stránka")
            @RequestParam(required = false) String cursor,
            @Parameter(description = "Veľkosť stránky PRÚDU (default 50, max 50)")
            @RequestParam(required = false) Integer limit) {

        // The access rule is not here: getFeed applies it in the service that owns it.
        return ResponseEntity.ok(
                projectEventFeedService.getFeed(projectId, cursor, limit, getCurrentUsername()));
    }

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }
}
