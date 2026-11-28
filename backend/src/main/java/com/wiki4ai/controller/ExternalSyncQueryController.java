package com.wiki4ai.controller;

import com.wiki4ai.dto.ExternalDriftEntryDTO;
import com.wiki4ai.dto.ExternalMappingEntryDTO;
import com.wiki4ai.service.ExternalSyncQueryService;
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

import java.util.List;

/**
 * REST read surface of the external-tracker sync (WIKI4AI-231 MR 2): GET only
 * (WIKI4AI-148 guard); writes are MR 3. Outside the coordination path family
 * on purpose — project configuration reads, so the coordination snapshot,
 * MCP toolset and CLI stay untouched by this MR.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}")
@RequiredArgsConstructor
@Tag(name = "External tracker sync (read)",
        description = "Per-projektové mapovanie externých stavov a drift voči trackeru (WIKI4AI-231 MR2)")
public class ExternalSyncQueryController {

    private final ExternalSyncQueryService externalSyncQueryService;

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Mapovanie externých stavov projektu", description =
            "Riadky per-projektového mapovania wiki4ai stav → stav trackera (V44). " +
            "Parameter source (jira|github) voliteľný; bez neho všetky zdroje. " +
            "Prázdna množina je platný stav — porovnanie z nej urobí UNMAPPED_WIKI_STATUS.")
    @ApiResponse(responseCode = "200", description = "Mapovanie načítané")
    @ApiResponse(responseCode = "400", description = "Neznámy source")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje (alebo je súkromný)")
    @GetMapping("/external-mappings")
    public ResponseEntity<List<ExternalMappingEntryDTO>> getMappings(
            @Parameter(description = "ID projektu") @PathVariable Long projectId,
            @Parameter(description = "jira|github, voliteľné") @RequestParam(required = false)
            String source) {
        return ResponseEntity.ok(
                externalSyncQueryService.mappings(projectId, source, getCurrentUsername()));
    }

    @Operation(summary = "Drift work itemov voči trackeru", description =
            "Pre každý work item projektu viazaný na source porovná wiki4ai stav so " +
            "stavom trackera. Výsledok je IN_SYNC/DRIFT/UNMAPPED_WIKI_STATUS/" +
            "UNKNOWN_EXTERNAL_STATUS alebo explicitný UNMAPPABLE_REF/ISSUE_NOT_FOUND/" +
            "TRACKER_ERROR — každý viazaný item má práve jeden riadok, nič sa netichne.")
    @ApiResponse(responseCode = "200", description = "Drift načítaný (vrátane explicitných chýb)")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje (alebo je súkromný)")
    @ApiResponse(responseCode = "503", description = "Adaptér zdroja nie je nakonfigurovaný")
    @GetMapping("/external-drift")
    public ResponseEntity<List<ExternalDriftEntryDTO>> getDrift(
            @Parameter(description = "ID projektu") @PathVariable Long projectId,
            @Parameter(description = "jira|github, povinné") @RequestParam String source) {
        return ResponseEntity.ok(
                externalSyncQueryService.drift(projectId, source, getCurrentUsername()));
    }
}
