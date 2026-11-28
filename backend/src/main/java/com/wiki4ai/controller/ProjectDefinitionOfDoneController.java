package com.wiki4ai.controller;

import com.wiki4ai.dto.ProjectDefinitionOfDoneDTO;
import com.wiki4ai.dto.ProjectDefinitionOfDoneUpdateDTO;
import com.wiki4ai.service.ProjectDefinitionOfDoneService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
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
 * REST Controller for a project's definition of done (WIKI4AI-236 vrstva 2).
 * <p>
 * GET/POST only — the WIKI4AI-148 line the coordination surface keeps: a write
 * that replaces one small governance field is a POST of the whole value, not a
 * PUT/PATCH of the project. Enforcement lives in the service, as everywhere.
 * <p>
 * The refusal this setting produces is on the work item side, not here: a
 * {@code done} transition that does not meet the project's definition answers
 * <b>422</b> with {@code DEFINITION_OF_DONE_UNMET} (see
 * {@code WorkItemService.requireDefinitionOfDoneForDone}). A project without a
 * definition behaves exactly as before this feature existed.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/definition-of-done")
@RequiredArgsConstructor
@Tag(name = "Project definition of done",
        description = "Čo musí work item niesť, kým mu tento projekt dovolí 'done' (WIKI4AI-236)")
public class ProjectDefinitionOfDoneController {

    private final ProjectDefinitionOfDoneService definitionOfDoneService;

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Definition of done projektu", description =
            "Vráti definíciu (napr. 'result:tested') a jej rozložené požiadavky. Projekt bez "
                    + "definície vráti null a správa sa presne ako pred WIKI4AI-236. "
                    + "Súkromný projekt cudzieho volajúceho → 404.")
    @ApiResponse(responseCode = "200", description = "Definícia načítaná (vrátane null = žiadna)")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje (alebo je súkromný)")
    @GetMapping
    public ResponseEntity<ProjectDefinitionOfDoneDTO> getDefinition(
            @Parameter(description = "ID projektu") @PathVariable Long projectId) {
        return ResponseEntity.ok(definitionOfDoneService.getDefinition(projectId, getCurrentUsername()));
    }

    @Operation(summary = "Nastavenie definition of done (admin projektu)", description =
            "Nastaví definíciu celou hodnotou; povolený tvar požiadavky je 'result:<payloadKey>', "
                    + "oddelené čiarkou (napr. 'result:tested'). Prázdna hodnota definíciu vymaže. "
                    + "Porušenie tvaru → 400. Právo: vlastník projektu, ADMIN user alebo actor "
                    + "s admin rolou v projekte.")
    @ApiResponse(responseCode = "200", description = "Definícia uložená")
    @ApiResponse(responseCode = "400", description = "Definícia nezodpovedá gramatike 'result:<payloadKey>'")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je admin projektu")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje (alebo je súkromný)")
    @PostMapping
    public ResponseEntity<ProjectDefinitionOfDoneDTO> setDefinition(
            @Parameter(description = "ID projektu") @PathVariable Long projectId,
            @RequestBody ProjectDefinitionOfDoneUpdateDTO dto) {
        return ResponseEntity.ok(definitionOfDoneService.setDefinition(projectId, dto, getCurrentUsername()));
    }
}
