package com.wiki4ai.controller;

import com.wiki4ai.dto.WorkItemCancelRequestDTO;
import com.wiki4ai.service.WorkItemCancelService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /api/v1/work-items/{id}/cancel} — the card's retirement door
 * (WIKI4AI-237 §4). A separate controller so the existing WorkItemController
 * stays byte-identical (D-85); the rules live in {@link WorkItemCancelService}.
 */
@RestController
@RequiredArgsConstructor
public class WorkItemCancelController {

    private final WorkItemCancelService workItemCancelService;

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Vyradenie work itemu s povinným dôvodom", description =
            "Nastaví 'cancelled' (nikdy nemazuje) a zapíše dôvod do vlákna. 'reason' je povinný "
                    + "(400 bez neho). Položku 'claimed'/'running' nejde vyradiť potichu — 409 "
                    + "CANCEL_REQUIRES_RELEASE, agent ju musí najprv uvoľniť. 'dependents' rieši "
                    + "položky, ktoré na vyradenej čakajú: keep (zrušiť hrany, predvolené), "
                    + "cancel (vyradiť aj ne, rovnaký dôvod), redirect (preusmeriť hrany na "
                    + "'redirectTo', s kontrolou cyklu). Právo: owner/ADMIN/planner+.")
    @ApiResponse(responseCode = "200", description = "Položka vyradená")
    @ApiResponse(responseCode = "400", description = "Chýbajúci reason alebo neplatné dependents")
    @ApiResponse(responseCode = "403", description = "Nedostatočná rola (worker len navrhuje)")
    @ApiResponse(responseCode = "404", description = "Item neexistuje alebo je v cudzom súkromnom projekte")
    @ApiResponse(responseCode = "409", description = "CANCEL_REQUIRES_RELEASE alebo DEPENDENCY_CYCLE pri redirect")
    @PostMapping("/api/v1/work-items/{id}/cancel")
    public ResponseEntity<WorkItemCancelService.CancelResultView> cancel(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Valid @RequestBody WorkItemCancelRequestDTO request) {
        return ResponseEntity.ok(
                workItemCancelService.cancel(id, request, getCurrentUsername()));
    }
}
