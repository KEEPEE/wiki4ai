package com.wiki4ai.controller;

import com.wiki4ai.dto.ProjectEscalationPolicyDTO;
import com.wiki4ai.dto.ProjectEscalationPolicyUpdateDTO;
import com.wiki4ai.service.ProjectEscalationPolicyService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST Controller for a project's escalation policy (WIKI4AI-228, D-97).
 * <p>
 * The policy is <b>not a role</b>. D-97 rejected the tempting design — a
 * "director" role that carries authority — and chose a name on top of an
 * existing ceiling plus a per-project policy: who the director is, which
 * categories are reserved, and what the director's mandate says. Roles answer
 * "what may this actor do"; this answers "who decides when a question is
 * reserved". Conflating them would make a rename a privilege change.
 * <p>
 * There is deliberately no way to set {@code directorActorId} through this
 * surface. The director is designated by holding the {@code director} alias on
 * an actor assignment; the policy row keeps a mirror of that, written by the
 * same service call in one transaction. An endpoint that set the mirror
 * directly would let the two disagree, and the disagreement would be the thing
 * an agent trusts.
 * <p>
 * Reading is open to anyone who can see the project; writing requires the
 * project's admin. Enforcement lives in the service, as everywhere here.
 */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/escalation-policy")
@RequiredArgsConstructor
@Tag(name = "Project escalation policy",
        description = "Kto rozhoduje za ownera a ktoré kategórie sú vyhradené (WIKI4AI-228, D-97)")
public class ProjectEscalationPolicyController {

    private final ProjectEscalationPolicyService escalationPolicyService;

    /**
     * Get the current authenticated username from SecurityContext.
     * Returns "anonymous" if no authentication is present (for backward
     * compatibility with tests that run with security disabled).
     */
    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Eskalovaná politika projektu", description =
            "Vráti riaditeľa projektu, vyhradené kategórie a mandát. Projekt bez riaditeľa " +
            "má politiku: odpoveď prichádza aj bez záznamu v tabuľke a čítanie nič nezapíše. " +
            "Súkromný projekt patrí cudzím volajúcim ako 404.")
    @ApiResponse(responseCode = "200", description = "Politika načítaná (vrátane výchozích hodnôt)")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje (alebo je súkromný)")
    @GetMapping
    public ResponseEntity<ProjectEscalationPolicyDTO> getPolicy(
            @Parameter(description = "ID projektu") @PathVariable Long projectId) {
        return ResponseEntity.ok(escalationPolicyService.getPolicy(projectId, getCurrentUsername()));
    }

    @Operation(summary = "Zmena vyhradených kategórií a mandátu", description =
            "Mení iba vyhradené kategórie a mandát. 'directorActorId' sa touto cestou " +
            "nastaviť nedá — riaditeľa určuje alias 'director' na priradení actora " +
            "(PUT …/actors/{actorId}/alias) a zrkadlo v politike píše tá istá servisa. " +
            "Prázdny zoznam kategórie zmaže; null pole necháva byť. Mandát je obmedzený " +
            "na 2000 znakov, kategória na 64 a ich počet na 50.")
    @ApiResponse(responseCode = "200", description = "Politika uložená")
    @ApiResponse(responseCode = "400", description = "Prázdne telo, duplicitná alebo príliš dlhá kategória, mandát nad strop")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je admin projektu")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje (alebo je súkromný)")
    @PutMapping
    public ResponseEntity<ProjectEscalationPolicyDTO> updatePolicy(
            @Parameter(description = "ID projektu") @PathVariable Long projectId,
            @Parameter(description = "Vyhradené kategórie a mandát")
            @RequestBody ProjectEscalationPolicyUpdateDTO dto) {
        return ResponseEntity.ok(
                escalationPolicyService.updatePolicy(projectId, dto, getCurrentUsername()));
    }
}
