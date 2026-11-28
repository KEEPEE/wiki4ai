package com.wiki4ai.controller;

import com.wiki4ai.dto.ExternalIssueCreateRequestDTO;
import com.wiki4ai.service.ExternalIssueCreateService;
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
 * {@code POST /api/v1/work-items/{id}/external/create} — the stack form's
 * „vytvoriť Jira úlohu cez adaptér" (WIKI4AI-237 §2, gap A of the card).
 *
 * <p>A separate controller for the same reason {@code WorkItemCancelController}
 * is one: the existing {@code WorkItemController} stays byte-identical (D-85)
 * and the new door adds nothing to it. GET/POST only — the WIKI4AI-148
 * controller guard.
 *
 * <p>Same API for a human, a director and an agent: the MCP tool
 * {@code workitem_external_create} and the CLI call exactly this door. The
 * tracker credential is never in the request or the response — the adapter is
 * assembled server-side from environment configuration (231 MR2), so wiki4ai
 * holds no tracker secret and a caller cannot point it at another host.
 */
@RestController
@RequiredArgsConstructor
public class WorkItemExternalController {

    private final ExternalIssueCreateService externalIssueCreateService;

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Vytvorí úlohu v trackeri cez adaptér a viaže ju na item", description =
            "Adaptér 231 vytvorí jednu úlohu v Jire alebo GitHube (súhrn = názov itemu, opis = jeho "
                    + "telo) a výsledný ref sa viaže na work item tou istou update cestou, teda s auditom. "
                    + "'source' je povinný (jira|github), 'projectRef' tiež (kľúč Jira projektu alebo "
                    + "'owner/repo'). Item už viazaný → 409 ALREADY_BOUND, v trackeri nič nevznikne. "
                    + "Právo: owner/ADMIN/planner+. Token trackera nie je v tele ani v odpovedi.")
    @ApiResponse(responseCode = "200", description = "Úloha vytvorená a viazaná")
    @ApiResponse(responseCode = "400", description = "Chýbajúci source/projectRef alebo neznámy source")
    @ApiResponse(responseCode = "403", description = "Nedostatočná rola (worker len navrhuje)")
    @ApiResponse(responseCode = "404", description = "Item neexistuje alebo je v cudzom súkromnom projekte")
    @ApiResponse(responseCode = "409", description = "ALREADY_BOUND — item už má externý odkaz")
    @ApiResponse(responseCode = "503", description = "Adaptér nie je nakonfigurovaný alebo tracker odmietol vytvorenie")
    @PostMapping("/api/v1/work-items/{id}/external/create")
    public ResponseEntity<ExternalIssueCreateService.CreateResult> createExternal(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Valid @RequestBody ExternalIssueCreateRequestDTO request) {
        return ResponseEntity.ok(
                externalIssueCreateService.createForWorkItem(id, request, getCurrentUsername()));
    }
}
