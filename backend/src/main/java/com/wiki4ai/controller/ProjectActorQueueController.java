package com.wiki4ai.controller;

import com.wiki4ai.dto.WorkItemNextDTO;
import com.wiki4ai.dto.WorkItemQueueDTO;
import com.wiki4ai.dto.WorkItemQueueSetRequestDTO;
import com.wiki4ai.service.WorkItemQueueService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The work queue of an actor in a project (WIKI4AI-244).
 *
 * <h2>GET and POST only — the WIKI4AI-148 guard</h2>
 * Replacing a queue is a {@code POST} with the whole list in the body, not a PUT:
 * the controller-verb guard this project enforces by test allows nothing else, and
 * a full replacement is honestly an append to the item rows' label history under
 * optimistic locking anyway.
 *
 * <h2>{@code /me/next} and its 204</h2>
 * {@code GET /projects/{id}/actors/me/next} answers the card's "čo ďalej" in one
 * call: 200 with the first claimable queue entry (and the skipped ones with their
 * reasons), or 204 when the queue has nothing to hand out — in which case the
 * director has been notified through the inbox (see
 * {@code WorkItemQueueService.notifyQueueEmpty}, deduplicated, so repeated 204s
 * do not spam). The returned item is not claimed here; claiming stays the atomic
 * {@code POST /work-items/{id}/claim}, which is also what makes an optional claim
 * in the MCP tool safe against races.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/actors")
@RequiredArgsConstructor
@Tag(name = "Work queue", description = "Fronta práce work itemov pre agenta (WIKI4AI-244)")
public class ProjectActorQueueController {

    private final WorkItemQueueService workItemQueueService;

    @Operation(summary = "Fronta actora v projekte", description =
            "Vráti work itemy fronty actora v poradí. Každá položka má dôvod, prečo by ju "
                    + "scan 'next' preskočil (status, nesplnené after:). Cudzí súkromný projekt → 404.")
    @ApiResponse(responseCode = "200", description = "Fronta načítaná")
    @ApiResponse(responseCode = "404", description = "Projekt alebo actor neexistuje (alebo je projekt súkromný)")
    @GetMapping("/{actorId}/queue")
    public ResponseEntity<WorkItemQueueDTO> getQueue(
            @Parameter(description = "ID projektu") @PathVariable Long projectId,
            @Parameter(description = "ID actora") @PathVariable Long actorId) {
        return ResponseEntity.ok(workItemQueueService.getQueue(projectId, actorId, getCurrentUsername()));
    }

    @Operation(summary = "Nastavenie fronty (riaditeľ/planner)", description =
            "Nahradí frontu actora zoznamom ID work itemov v poradí. [] frontu vyprázdni. "
                    + "Povinné: vlastník projektu, ADMIN user alebo actor s rolou planner+. "
                    + "ID z iného projektu → 400. Duplicitné ID → 400.")
    @ApiResponse(responseCode = "200", description = "Fronta uložená, vráti uložené poradie")
    @ApiResponse(responseCode = "400", description = "Duplicitné ID alebo ID mimo projektu")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je riaditeľ/planner projektu")
    @ApiResponse(responseCode = "404", description = "Projekt alebo actor neexistuje")
    @PostMapping("/{actorId}/queue")
    public ResponseEntity<WorkItemQueueDTO> setQueue(
            @Parameter(description = "ID projektu") @PathVariable Long projectId,
            @Parameter(description = "ID actora") @PathVariable Long actorId,
            @Valid @RequestBody WorkItemQueueSetRequestDTO dto) {
        return ResponseEntity.ok(workItemQueueService.setQueue(
                projectId, actorId, dto.getItemIds(), getCurrentUsername()));
    }

    @Operation(summary = "Ďalšia položka fronty pre mňa", description =
            "Vráti prvú položku fronty volajúceho actora, ktorá je 'ready' a nemá nesplnenú "
                    + "závislosť after:, vrátane preskočených položiek s dôvodmi. "
                    + "Nič claimnuteľné → 204 a riaditeľ dostane inbox udalosť 'fronta prázdna' "
                    + "(handoff komentár, deduplikovaný). Claim sa robí až POST /work-items/{id}/claim. "
                    + "WIKI4AI-251: ak sa okno aktéra — alebo zdroja, ktorý položka drží — "
                    + "zatvára v prahu wiki4ai.availability.window-closing-minutes, odpoveď nesie "
                    + "pole windowClosing s rovnakým faktom, na ktorý claim odpovie "
                    + "409 WINDOW_CLOSING. Položka sa vráti aj tak: fronta plná work itemov "
                    + "nesmie byť nahlásená ako prázdna len preto, že sa zatvára okno.")
    @ApiResponse(responseCode = "200", description =
            "Ďalšia položka vrátená; pole windowClosing (voliteľné) hovorí, že claim by bol "
                    + "odmietnutý pre zatvárajúce sa okno")
    @ApiResponse(responseCode = "204", description = "Fronta je prázdna alebo neclaimnuteľná")
    @ApiResponse(responseCode = "403", description = "Credential nema actora, alebo nie som člen projektu")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje alebo je súkromný")
    @GetMapping("/me/next")
    public ResponseEntity<WorkItemNextDTO> next(
            @Parameter(description = "ID projektu") @PathVariable Long projectId) {
        return workItemQueueService.next(projectId, getCurrentUsername())
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }
}
