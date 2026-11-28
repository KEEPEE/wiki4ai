package com.wiki4ai.controller;

import com.wiki4ai.dto.QueueReorderRequestDTO;
import com.wiki4ai.service.QueueStackService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The human-facing stack endpoints (WIKI4AI-237 §7): {@code GET /queue} is the
 * one read the overview screen renders, {@code POST /queue/reorder} is the
 * guarded move. GET/POST only — the WIKI4AI-148 controller guard.
 *
 * <p>Same API for human, director and agent: nothing here is UI-specific, and
 * the MCP tools {@code queue_view} / {@code queue_move} call exactly these two
 * doors. The reorder's 409 carries the gate's own {@code DEPENDENCY_BLOCKED}
 * token with every violated pair named, which is what lets the UI show a list
 * of blockers instead of a generic error.
 */
@RestController
@RequestMapping("/api/v1/queue")
@RequiredArgsConstructor
public class QueueStackController {

    private final QueueStackService queueStackService;

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Zásobník v poradí, v akom ho agenti berú", description =
            "Jeden read celého zásobníka: položky zoradené podľa pravidiel queue_next "
                    + "(chyba aktívnej kampane, priorita, pozícia vo fronte, id). waitingOn "
                    + "obsahuje rovnaké blokovacie reťazce ako 409 DEPENDENCY_BLOCKED pri claim. "
                    + "Filtre: campaign (názov), projectId, kind=bug, blocked=true.")
    @ApiResponse(responseCode = "200", description = "Zásobník načítaný")
    @GetMapping
    public ResponseEntity<QueueStackService.StackViewDTO> viewStack(
            @Parameter(description = "Názov kampane") @RequestParam(required = false) String campaign,
            @Parameter(description = "Id projektu") @RequestParam(required = false) Long projectId,
            @Parameter(description = "kind=bug — len chyby") @RequestParam(required = false) String kind,
            @Parameter(description = "blocked=true — len blokované položky")
            @RequestParam(required = false) Boolean blocked) {
        return ResponseEntity.ok(
                queueStackService.stack(campaign, projectId, kind, blocked, getCurrentUsername()));
    }

    @Operation(summary = "Presun v zásobníku (strážený závislosťami)", description =
            "Nové relatívne poradie itemov jedného projektu. Uloží sa ako pozície fronty "
                    + "z WIKI4AI-244 (labely queue:<actorId>:<position>) — žiadne nové poradie "
                    + "v dátach. Presun, ktorý by dostal item pod niečo, na čo čaká "
                    + "(natívna závislosť alebo after: label), sa odmietne 409 "
                    + "DEPENDENCY_BLOCKED so zoznamom porušení. Právo: owner/ADMIN/planner+.")
    @ApiResponse(responseCode = "200", description = "Poradie přepsané")
    @ApiResponse(responseCode = "400", description = "Chýbajúce alebo duplicitné id")
    @ApiResponse(responseCode = "403", description = "Nedostatočná rola")
    @ApiResponse(responseCode = "409", description = "DEPENDENCY_BLOCKED — presun porušuje závislosti")
    @PostMapping("/reorder")
    public ResponseEntity<QueueStackService.ReorderResultDTO> reorder(
            @RequestBody QueueReorderRequestDTO request) {
        return ResponseEntity.ok(queueStackService.reorder(
                request.getProjectId(), request.getItemIds(), getCurrentUsername()));
    }
}
