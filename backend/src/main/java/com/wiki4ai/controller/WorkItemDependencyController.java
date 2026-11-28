package com.wiki4ai.controller;

import com.wiki4ai.dto.CampaignCreateRequestDTO;
import com.wiki4ai.dto.CampaignDependencyRequestDTO;
import com.wiki4ai.dto.CampaignItemRequestDTO;
import com.wiki4ai.dto.WorkItemDependencyRequestDTO;
import com.wiki4ai.service.WorkItemDependencyService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Native dependencies and campaigns of the work stack (WIKI4AI-236).
 * <p>
 * The dependency pair is GET/POST, and since WIKI4AI-268 also DELETE for one edge.
 * 236 deliberately shipped no delete verb — a gate was set by POST and only ever
 * opened by its target finishing. That assumption deadlocked a real stack (MyHood:
 * a slice depending on its own epic, the epic waiting on its slices, and no door to
 * remove the edge short of cancelling an item). DELETE is the door this adds: it
 * removes exactly one edge, under the same director permission that armed it
 * (owner/ADMIN/planner+), and records {@code dependency_removed} on the item's
 * timeline. The WIKI4AI-148 guard survives where it was drawn: campaigns and their
 * gates are still set by POST and never edited by PUT/DELETE — the widening is
 * scoped to item edges, where the incident proved the absence was a defect.
 * <p>
 * The {@code /work-items/{id}/dependencies} pair is inside the coordination
 * snapshot family, so it carries MCP tools ({@code workitem_dependencies_add},
 * {@code workitem_dependencies_get}, and since WIKI4AI-268
 * {@code workitem_dependencies_remove}) — the parity ratchet of WIKI4AI-235 stays
 * closed. {@code /campaigns} is outside the snapshot's path families by design of
 * that snapshot (its COORDINATION_PATHS list), so campaigns do not widen it.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Work dependencies", description = "Natívne dependsOn a kampane zásobníka (WIKI4AI-236)")
public class WorkItemDependencyController {

    private final WorkItemDependencyService workItemDependencyService;

    @Operation(summary = "Natívne závislosti work itemu", description =
            "Vráti dependsOn položky so stavmi závislostí, kampane v ktorých je, a campaign "
                    + "blockery, ktoré dnes bránia ready/claim. Cudzí súkromný projekt → 404.")
    @ApiResponse(responseCode = "200", description = "Závislosti načítané")
    @ApiResponse(responseCode = "403", description = "Nie som autentizovaný")
    @ApiResponse(responseCode = "404", description = "Work item neexistuje (alebo je v cudzom súkromnom projekte)")
    @GetMapping("/api/v1/work-items/{id}/dependencies")
    public ResponseEntity<WorkItemDependencyService.DependenciesView> getDependencies(
            @Parameter(description = "ID work itemu") @PathVariable Long id) {
        return ResponseEntity.ok(workItemDependencyService.dependenciesOf(id, getCurrentUsername()));
    }

    @Operation(summary = "Pridať natívnu závislosť (owner/ADMIN/planner+)", description =
            "body {\"dependsOn\":[<itemId>,...]} — item sa nedá dať do 'ready' ani claimnúť, "
                    + "kým závislosti nie sú done/cancelled. Idempotentné. Závislosť na sebe → 400. "
                    + "Neznáme ID → 404. Cyklus → 409 s tokenom DEPENDENCY_CYCLE. "
                    + "WIKI4AI-263: ak cieľ vyzerá ako epik (label epic, child itemy, veľa "
                    + "závislých), odpoveď prinesie aditívne pole 'warnings' s tokenom "
                    + "EPIC_DEPENDENCY a odporúčaním mäkkého 'after:<ref> labelu (WIKI4AI-244) "
                    + "alebo admin-zavretia epiku (PUT status=done, WIKI4AI-263). Hrana sa "
                    + "vytvorí aj tak — varovanie nič neodmieta. "
                    + "WIKI4AI-268: rovnaký kanál 'warnings' prinesie aj token PARENT_DEPENDENCY, "
                    + "ak cieľ je rodič daného itemu (parent_id) alebo jeho dieťa — parent↔dependsOn "
                    + "je tvar deadlocku (rez závisí od epiku, epik čaká na rezy); opäť len varovanie, "
                    + "hrana vznikne.")
    @ApiResponse(responseCode = "200", description = "Závislosti po pridaní (aditívne warnings pri epiku)")
    @ApiResponse(responseCode = "400", description = "Chýba dependsOn alebo závislosť na sebe")
    @ApiResponse(responseCode = "403", description = "Nie som owner/ADMIN/planner+ projektu itemu")
    @ApiResponse(responseCode = "404", description = "Item alebo cieľ závislosti neexistuje")
    @ApiResponse(responseCode = "409", description = "Cyklus závislostí (DEPENDENCY_CYCLE)")
    @PostMapping("/api/v1/work-items/{id}/dependencies")
    public ResponseEntity<WorkItemDependencyService.DependenciesView> addDependencies(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @RequestBody WorkItemDependencyRequestDTO dto) {
        List<Long> dependsOn = dto == null ? List.of() : dto.getDependsOn();
        WorkItemDependencyService.DependenciesView view = null;
        if (dependsOn == null || dependsOn.isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        // WIKI4AI-263: one request may add several edges; the epic advisories of all of
        // them belong in the one response the caller reads. The view of the last add is
        // the final state anyway — it is the same view every add recomputes.
        List<String> warnings = new java.util.ArrayList<>();
        for (Long target : dependsOn) {
            view = workItemDependencyService.addDependency(id, target, getCurrentUsername());
            if (view.warnings() != null) {
                warnings.addAll(view.warnings());
            }
        }
        if (!warnings.isEmpty()) {
            view = view.withWarnings(warnings);
        }
        return ResponseEntity.ok(view);
    }

    @Operation(summary = "Odstrániť natívnu závislosť (owner/ADMIN/planner+)", description =
            "WIKI4AI-268: odstráni jednu hranu dependsOn <id> → <dependsOnId>. Oprávnenie je "
                    + "rovnaké ako pri pridaní (owner/ADMIN/planner+ projektu itemu) — kto bránu "
                    + "zamknú, ten ju odomkne. Neexistujúca hrana → 404 (konvencia coordinačného "
                    + "API: neexistujúci zdroj nie je tiché 204). Odstránenie znovu otvorí ready "
                    + "gate: item s jedinou nesplnenou hranou po ňom prejde backlog→ready bežným "
                    + "PUT. Cyklus sa odstránením netvorí, preto tu žiadna cycle-check nie je. "
                    + "Zmena je zaznamenaná na timeline itemu ako event 'dependency_removed' "
                    + "(work_item_events, viditeľný aj v project events feede).")
    @ApiResponse(responseCode = "204", description = "Hrana odstránená")
    @ApiResponse(responseCode = "403", description = "Nie som owner/ADMIN/planner+ projektu itemu")
    @ApiResponse(responseCode = "404", description = "Item neexistuje (alebo je v cudzom súkromnom projekte), alebo hrana neexistuje")
    @DeleteMapping("/api/v1/work-items/{id}/dependencies/{dependsOnId}")
    public ResponseEntity<Void> removeDependency(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Parameter(description = "ID itemu, na ktorom item závisí (cieľ hrany)")
            @PathVariable Long dependsOnId) {
        workItemDependencyService.removeDependency(id, dependsOnId, getCurrentUsername());
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Kampane", description =
            "Zoznam kampaní s počtom položiek, počtom done a vlastnou závislosťou. "
                    + "Stav kampane sa počíta z položiek — nikdy sa nepíše.")
    @ApiResponse(responseCode = "200", description = "Kampane načítané")
    @ApiResponse(responseCode = "403", description = "Nie som autentizovaný")
    @GetMapping("/api/v1/campaigns")
    public ResponseEntity<List<WorkItemDependencyService.CampaignView>> listCampaigns() {
        return ResponseEntity.ok(workItemDependencyService.listCampaigns(getCurrentUsername()));
    }

    @Operation(summary = "Vytvoriť kampaň", description =
            "Názov je globálne unikátny. Duplicitný → 409.")
    @ApiResponse(responseCode = "201", description = "Kampaň vytvorená")
    @ApiResponse(responseCode = "400", description = "Chýba názov")
    @ApiResponse(responseCode = "409", description = "Kampaň s týmto názvom už existuje")
    @PostMapping("/api/v1/campaigns")
    public ResponseEntity<WorkItemDependencyService.CampaignView> createCampaign(
            @RequestBody CampaignCreateRequestDTO dto) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(workItemDependencyService.createCampaign(
                        dto == null ? null : dto.getName(), getCurrentUsername()));
    }

    @Operation(summary = "Detail kampane", description =
            "Položky (titulok len pre projekty, ktoré vidím), závislosti kampane a čo ju dnes blokuje.")
    @ApiResponse(responseCode = "200", description = "Detail načítaný")
    @ApiResponse(responseCode = "404", description = "Kampaň neexistuje")
    @GetMapping("/api/v1/campaigns/{id}")
    public ResponseEntity<WorkItemDependencyService.CampaignDetailView> campaignDetail(
            @Parameter(description = "ID kampane") @PathVariable Long id) {
        return ResponseEntity.ok(workItemDependencyService.campaignDetail(id, getCurrentUsername()));
    }

    @Operation(summary = "Pridať položku do kampane (owner/ADMIN/planner+ projektu položky)",
            description = "Členstvo aktivuje gate na položkách projektu, preto o ňom rozhoduje "
                    + "riaditeľ toho projektu. Idempotentné.")
    @ApiResponse(responseCode = "200", description = "Detail kampane po pridaní")
    @ApiResponse(responseCode = "403", description = "Nie som owner/ADMIN/planner+ projektu položky")
    @ApiResponse(responseCode = "404", description = "Kampaň alebo item neexistuje")
    @PostMapping("/api/v1/campaigns/{id}/items")
    public ResponseEntity<WorkItemDependencyService.CampaignDetailView> addCampaignItem(
            @Parameter(description = "ID kampane") @PathVariable Long id,
            @RequestBody CampaignItemRequestDTO dto) {
        return ResponseEntity.ok(workItemDependencyService.addCampaignItem(
                id, dto == null ? null : dto.getWorkItemId(), getCurrentUsername()));
    }

    @Operation(summary = "Kampaň závisli od inej kampane", description =
            "\"wiki4ai až po myhood\": položky čakajúcej kampane nedajú sa dať do 'ready' ani "
                    + "claimnúť, kým druhá kampaň nie je done. Uvoľnenie je počítané, nie písané. "
                    + "Cyklus → 409 s tokenom DEPENDENCY_CYCLE.")
    @ApiResponse(responseCode = "200", description = "Detail kampane po pridaní závislosti")
    @ApiResponse(responseCode = "400", description = "Chýba ID alebo závislosť na sebe")
    @ApiResponse(responseCode = "404", description = "Kampaň neexistuje")
    @ApiResponse(responseCode = "409", description = "Cyklus kampaní (DEPENDENCY_CYCLE)")
    @PostMapping("/api/v1/campaigns/{id}/dependencies")
    public ResponseEntity<WorkItemDependencyService.CampaignDetailView> addCampaignDependency(
            @Parameter(description = "ID kampane") @PathVariable Long id,
            @RequestBody CampaignDependencyRequestDTO dto) {
        return ResponseEntity.ok(workItemDependencyService.addCampaignDependency(
                id, dto == null ? null : dto.getDependsOnCampaignId(), getCurrentUsername()));
    }

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }
}
