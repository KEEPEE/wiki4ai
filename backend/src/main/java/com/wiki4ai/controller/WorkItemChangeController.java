package com.wiki4ai.controller;

import com.wiki4ai.dto.WorkItemChangeDTO;
import com.wiki4ai.dto.WorkItemChangeMirrorRequestDTO;
import com.wiki4ai.dto.WorkItemChangeRequestDTO;
import com.wiki4ai.service.WorkItemChangeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

/**
 * Endpoints {@code WIKI4AI-230}: {@code POST}, {@code GET} on
 * {@code /api/v1/work-items/{id}/changes} and {@code POST …/changes/{changeId}/mirror}.
 *
 * <h2>Controller of its own, for the same reason the comment one is</h2>
 * {@code WorkItemControllerTest} is a {@code @WebMvcTest} slice that mocks
 * {@code WorkItemService} and nothing else; handing {@code WorkItemController} a second
 * collaborator would fail that context before any assertion ran, and editing somebody
 * else's test to fix it is not this story's to do. The routes do not collide
 * ({@code /{id}}, {@code /{id}/changes}, {@code /{id}/changes/{changeId}/mirror} are
 * distinct paths) and SecurityConfig needs no change — all three fall under
 * {@code anyRequest().authenticated()}.
 *
 * <h2>No PUT, no DELETE</h2>
 * A change row is a fact about a merge request. Its identity is fixed at registration
 * (the natural key is what the adapter uses to find the row again) and its state is
 * whatever the VCS says now, so there is no legitimate "set the whole row" operation.
 * Two writes with different fields cover every real action: register, and mirror.
 *
 * <h2>List is a bare list, not a Page</h2>
 * Comments are paginated because a thread grows without bound. Changes are not: they
 * are bounded by the number of merge requests one work item ever had, and the order is
 * semantic (stack order by id), so splitting it into pages would let a reader see a
 * dependent change without the change it depends on.
 *
 * <h2>Nothing is decided here</h2>
 * Access (404 / 403), the allowed values (400) and idempotency are decided in
 * {@code WorkItemChangeService} and translated to statuses by
 * {@code GlobalExceptionHandler}. No parameter names an actor: attribution of a change
 * is not a thing this story records — a change belongs to a VCS, not to whoever
 * happened to report it.
 */
@RestController
@RequestMapping("/api/v1/work-items")
@RequiredArgsConstructor
@Tag(name = "Work item changes",
        description = "Zmeny (merge requesty) via work item a ich zrkadlo z VCS (WIKI4AI-230)")
public class WorkItemChangeController {

    private final WorkItemChangeService workItemChangeService;

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Zaregistrovať zmenu", description =
            "Priradí change request (provider + projectRef + iid) k work itemu. "
                    + "Idempotentné: druhé POST s tou istou identitou vráti ten istý riadok a 200, "
                    + "nie 409 — poller, ktorý beží pravidelne, nie je chyba klienta. "
                    + "provider: gitlab | github. targetBranch default main. "
                    + "dependsOnChangeId radí stack v rámci jedného work itemu. "
                    + "Stav zmeny sa tu nedáva — patrí do mirroru.")
    @ApiResponse(responseCode = "201", description = "Zmena vytvorená")
    @ApiResponse(responseCode = "200", description = "Zmena už existovala (idempotentné opakovanie)")
    @ApiResponse(responseCode = "400", description = "Neznámy provider, chýbajúce iid, cudzia závislosť")
    @ApiResponse(responseCode = "403", description = "Cudzí public projekt, alebo credential bez actora")
    @ApiResponse(responseCode = "404", description = "Work item neexistuje alebo je v cudzom súkromnom projekte")
    @PostMapping("/{id}/changes")
    public ResponseEntity<WorkItemChangeDTO> registerChange(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Parameter(description = "Identita zmeny a voliteľná závislosť")
            @RequestBody WorkItemChangeRequestDTO dto) {

        WorkItemChangeService.Registration result =
                workItemChangeService.register(id, dto, getCurrentUsername());

        // Status rozlišuje vytvorenie od idempotentného opakovania: 201 len keď
        // riadok práve vznikol. Location always names the collection, nie
        // /changes/{id}: jednotlivú zmenu nič nečíta po id — zoznam je jediná
        // cesta, ako sa k nej vrátiť, a Location hlásajúci neexistujúcu routu by
        // bol sľub, ktorý toto API nedrží.
        return ResponseEntity
                .status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .location(URI.create("/api/v1/work-items/" + id + "/changes"))
                .body(result.dto());
    }

    @Operation(summary = "Zmeny work itemu", description =
            "Zmeny jedného work itemu v poradí, v akom na seba nadväzujú (id ASC). "
                    + "Bez stránkovania: ich počet je viazaný na počet merge requestov tohto itemu "
                    + "a poradie je významové. blocksChangeIds hovorí, ktoré zmeny čakajú na túto. "
                    + "createdAtUtc/updatedAtUtc sú dvojníky naivných časov (WIKI4AI-221). "
                    + "Cudzí súkromný projekt → 404. Cudzí public projekt → 403.")
    @ApiResponse(responseCode = "200", description = "Zmeny načítané")
    @ApiResponse(responseCode = "403", description = "Item je vo verejnom projekte, v ktorom nemáš rolu")
    @ApiResponse(responseCode = "404", description = "Work item neexistuje alebo je v cudzom súkromnom projekte")
    @GetMapping("/{id}/changes")
    public ResponseEntity<List<WorkItemChangeDTO>> listChanges(
            @Parameter(description = "ID work itemu") @PathVariable Long id) {
        return ResponseEntity.ok(workItemChangeService.list(id, getCurrentUsername()));
    }

    @Operation(summary = "Aktualizovať zrkadlo zmeny", description =
            "Píše to, čo o zmene hovorí VCS: state (opened|merged|closed), "
                    + "ciStatus (unknown|running|success|failed), hasConflicts, behindMain. "
                    + "Všetky polia voliteľné — poslané prepíš, ne poslané nechaj. "
                    + "Identita zmeny sa tu meniť nedá, preto nie je PUT. "
                    + "changeId z iného work itemu → 404, existencia sa nezjaví.")
    @ApiResponse(responseCode = "200", description = "Zrkadlo aktualizované")
    @ApiResponse(responseCode = "400", description = "Neznámy state/ciStatus alebo záporné behindMain")
    @ApiResponse(responseCode = "403", description = "Cudzí public projekt, alebo credential bez actora")
    @ApiResponse(responseCode = "404", description = "Work item alebo zmena neexistuje (pod týmto itemom)")
    @PostMapping("/{id}/changes/{changeId}/mirror")
    public ResponseEntity<WorkItemChangeDTO> mirrorChange(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Parameter(description = "ID zaregistrovanej zmeny") @PathVariable Long changeId,
            @Parameter(description = "Hodnoty zrkadla, všetky voliteľné")
            @RequestBody(required = false) WorkItemChangeMirrorRequestDTO dto) {
        return ResponseEntity.ok(
                workItemChangeService.mirror(id, changeId, dto, getCurrentUsername()));
    }
}
