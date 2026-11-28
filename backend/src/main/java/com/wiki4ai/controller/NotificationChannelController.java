package com.wiki4ai.controller;

import com.wiki4ai.dto.NotificationChannelDTO;
import com.wiki4ai.dto.NotificationChannelRequestDTO;
import com.wiki4ai.dto.NotificationDTO;
import com.wiki4ai.dto.NotificationPolicyDTO;
import com.wiki4ai.dto.NotificationPolicyRequestDTO;
import com.wiki4ai.dto.NotifyRequestDTO;
import com.wiki4ai.dto.NotifyResultDTO;
import com.wiki4ai.dto.ProjectDTO;
import com.wiki4ai.service.NotificationChannelService;
import com.wiki4ai.service.ProjectService;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REST dvere notifikačných kanálov (WIKI4AI-233). Iba GET/POST (stráž WIKI4AI-148);
 * čítanie nikdy nič neprepíše. Kanály a politiky sú nad inboxom, nie namiesto neho:
 * inbox, komentáre ani ich GET sa touto kartou nemenia — notifikácia je outbox riadok,
 * nie komentár a nie stream inboxu.
 * <p>
 * Rozhodnutie karty (a): wiki4ai deklaruje cieľ a pravidlo tlmenia; skutočné
 * odoslanie robí externý odosielateľ z outboxu. Preto tu nie je žiadne
 * „send now“ — wiki4ai nepozná tajomstvá SMTP/Telegramu a nesmie ich poznať.
 */
@RestController
@RequestMapping("/api/v1/projects/{slug}")
@RequiredArgsConstructor
@Tag(name = "Project notification channels",
        description = "Kam chodia rozhodnutia a eskalácie a kedy sa neposielajú (WIKI4AI-233)")
public class NotificationChannelController {

    private final NotificationChannelService notificationChannelService;
    private final ProjectService projectService;

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    private Long resolveProjectId(String slug) {
        ProjectDTO project = projectService.getProjectBySlug(slug, getCurrentUsername());
        return project.getId();
    }

    @Operation(summary = "Kanály projektu", description =
            "Vráti kanál pre každú rolu adresáta (owner/director) — typ kanála a adresu. "
                    + "Súkromný projekt je pre cudzie volajúce 404. Čítanie nič nezapíše.")
    @ApiResponse(responseCode = "200", description = "Zoznam kanálov")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje alebo ho volateľ nevidí")
    @GetMapping("/notification-channels")
    public ResponseEntity<List<NotificationChannelDTO>> listChannels(
            @Parameter(description = "Slug projektu") @PathVariable String slug) {
        return ResponseEntity.ok(
                notificationChannelService.listChannels(resolveProjectId(slug), getCurrentUsername()));
    }

    @Operation(summary = "Nastaviť kanál role", description =
            "Upsert kanála pre rolu owner/director (typ + cieľ). Výmena Telegramu za "
                    + "e-mail je Upsert na tej istej rolí — agenti sa nemenia. Admin projektu. "
                    + "Neadresovateľný cieľ pre daný typ je 400, nie tichý súhlas.")
    @ApiResponse(responseCode = "201", description = "Kanál nastavený")
    @ApiResponse(responseCode = "400", description = "Chýbajúce pole, neznáma rola, zlý typ alebo neadresovateľný cieľ")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je admin projektu")
    @ApiResponse(responseCode = "422", description = "Cieľ obsahuje tajomstvo (SecretGuard, WIKI4AI-234) — v chybe je len druh a pozícia, nikdy hodnota")
    @PostMapping("/notification-channels")
    public ResponseEntity<NotificationChannelDTO> setChannel(
            @Parameter(description = "Slug projektu") @PathVariable String slug,
            @Parameter(description = "role, channelType, target, voliteľne enabled")
            @RequestBody NotificationChannelRequestDTO dto) {
        return ResponseEntity.status(HttpStatus.CREATED).body(
                notificationChannelService.setChannel(resolveProjectId(slug), dto, getCurrentUsername()));
    }

    @Operation(summary = "Politiky projektu", description =
            "Ktorý typ udalosti ide ktorej role (event_type → owner|director). Jedna "
                    + "politika na typ: otázka smerujúca directorovi sa nikdy nedostane "
                    + "ownerovi, lebo druhý riadok pre ňu nie je.")
    @ApiResponse(responseCode = "200", description = "Zoznam politík")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje alebo ho volateľ nevidí")
    @GetMapping("/notification-policies")
    public ResponseEntity<List<NotificationPolicyDTO>> listPolicies(
            @Parameter(description = "Slug projektu") @PathVariable String slug) {
        return ResponseEntity.ok(
                notificationChannelService.listPolicies(resolveProjectId(slug), getCurrentUsername()));
    }

    @Operation(summary = "Nastaviť politiku", description =
            "Upsert politiky eventType → role. Admin projektu.")
    @ApiResponse(responseCode = "201", description = "Politika nastavená")
    @ApiResponse(responseCode = "400", description = "Chýbajúce pole, neznáma rola alebo zlý token eventType")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je admin projektu")
    @PostMapping("/notification-policies")
    public ResponseEntity<NotificationPolicyDTO> setPolicy(
            @Parameter(description = "Slug projektu") @PathVariable String slug,
            @Parameter(description = "eventType, role")
            @RequestBody NotificationPolicyRequestDTO dto) {
        return ResponseEntity.status(HttpStatus.CREATED).body(
                notificationChannelService.setPolicy(resolveProjectId(slug), dto, getCurrentUsername()));
    }

    @Operation(summary = "notify(kind, text)", description =
            "Jediné, čo agent volá: kam to ide, rozhoduje politika + kanál projektu. "
                    + "dedupKey tlmí duplikáty tej istej epizódy — druhé vyhodnotenie "
                    + "vráti 'suppressed' a jeden riadok, nie dva (vzor WIKI4AI-239). "
                    + "Bez politiky alebo bez kanála role je 409 s explicitným dôvodom, "
                    + "nikdy tiché preskočenie.")
    @ApiResponse(responseCode = "201", description = "created (riadok v outboxu) alebo suppressed (epizóda už nahlásená)")
    @ApiResponse(responseCode = "400", description = "Chýbajúci kind/text, zlý token, text nad 4000 znakov")
    @ApiResponse(responseCode = "409", description = "Neadresovateľné: chýba politika alebo enabled kanál role — nič neodoslané")
    @ApiResponse(responseCode = "422", description = "Text obsahuje tajomstvo (WIKI4AI-234) — v chybe je len druh a pozícia")
    @PostMapping("/notifications")
    public ResponseEntity<NotifyResultDTO> notify(
            @Parameter(description = "Slug projektu") @PathVariable String slug,
            @Parameter(description = "kind, text, voliteľne workItemId a dedupKey")
            @RequestBody NotifyRequestDTO dto) {
        return ResponseEntity.status(HttpStatus.CREATED).body(
                notificationChannelService.notify(resolveProjectId(slug), dto, getCurrentUsername()));
    }

    @Operation(summary = "Outbox projektu", description =
            "Riadky, ktoré si vyzdvihne externý odosielateľ. Default len 'pending'; "
                    + "'sent' vráti odoslané, 'all' oboje. Adresa adresaťa je verejná, "
                    + "tajomstvo v tele ani v odpovedi nie je.")
    @ApiResponse(responseCode = "200", description = "Zoznam riadkov outboxu")
    @ApiResponse(responseCode = "400", description = "Neplatná hodnota parametra state")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje alebo ho volateľ nevidí")
    @GetMapping("/notifications")
    public ResponseEntity<List<NotificationDTO>> listNotifications(
            @Parameter(description = "Slug projektu") @PathVariable String slug,
            @Parameter(description = "pending (default) | sent | all")
            @RequestParam(name = "state", defaultValue = "pending") String state) {
        return ResponseEntity.ok(notificationChannelService
                .listNotifications(resolveProjectId(slug), state, getCurrentUsername()));
    }

    @Operation(summary = "Potvrdiť odoslanie", description =
            "Externý odosielateľ označí riadok za 'sent'. Idempotentné — opakované "
                    + "potvrdenie nič nemení. Admin projektu.")
    @ApiResponse(responseCode = "200", description = "Riadok označený (alebo už označený bol)")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je admin projektu")
    @ApiResponse(responseCode = "409", description = "Riadok nepatrí do projektu")
    @PostMapping("/notifications/{notificationId}/sent")
    public ResponseEntity<NotificationDTO> markSent(
            @Parameter(description = "Slug projektu") @PathVariable String slug,
            @Parameter(description = "ID riadku outboxu") @PathVariable Long notificationId) {
        return ResponseEntity.ok(notificationChannelService
                .markSent(resolveProjectId(slug), notificationId, getCurrentUsername()));
    }
}
