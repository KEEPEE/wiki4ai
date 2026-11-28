package com.wiki4ai.controller;

import com.wiki4ai.dto.ActorAlertDTO;
import com.wiki4ai.dto.ActorAvailabilityDTO;
import com.wiki4ai.dto.ActorAvailabilityRequestDTO;
import com.wiki4ai.dto.ActorCreateDTO;
import com.wiki4ai.dto.ActorDTO;
import com.wiki4ai.dto.ActorEventDTO;
import com.wiki4ai.dto.ActorEventRequestDTO;
import com.wiki4ai.dto.ActorHeartbeatDTO;
import com.wiki4ai.dto.ActorOverrideDTO;
import com.wiki4ai.dto.ActorOverrideRequestDTO;
import com.wiki4ai.dto.ActorScheduleDTO;
import com.wiki4ai.dto.ActorUpdateDTO;
import com.wiki4ai.dto.ActorWhoamiDTO;
import com.wiki4ai.service.ActorAvailabilityService;
import com.wiki4ai.service.ActorHealthService;
import com.wiki4ai.service.ActorService;
import com.wiki4ai.service.ApiTokenService;
import com.wiki4ai.service.RequestActorResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * REST Controller for the actor registry (WIKI4AI-131).
 * Endpoints are versioned under /api/v1/actors.
 * <p>
 * Ownership: only the actor's owner or an ADMIN may update or delete an actor
 * (enforced in ActorService — the JWT filter grants ROLE_USER to everyone, so
 * nothing role-specific is configured here). Anyone else gets 403 Forbidden.
 */
@RestController
@RequestMapping("/api/v1/actors")
@RequiredArgsConstructor
@Tag(name = "Actors", description = "API pre register agentov — agent / human / service")
public class ActorController {

    private final ActorService actorService;

    /**
     * Token side of the actor API (WIKI4AI-137): the kill switch revokes an actor's
     * tokens, which is token business, so it goes through ApiTokenService — where the
     * ownership rule and the cache eviction live — and not through ActorService.
     */
    private final ApiTokenService apiTokenService;

    /**
     * Reads the caller's identity off the authenticated request (WIKI4AI-134).
     * The actor id used for attribution and for whoami comes from here and from
     * nowhere else — never from the body, a query parameter or a header.
     */
    private final RequestActorResolver requestActorResolver;

    /**
     * Health reports of an agent (WIKI4AI-232). A separate service on purpose: the
     * actor registry answers "who is this and is it alive", the health log answers
     * "what is happening inside its session", and the two have different readers.
     * Ownership is still asked of {@link ActorService}, not reimplemented here.
     */
    private final ActorHealthService actorHealthService;

    /**
     * Availability of an actor (WIKI4AI-251 MR2): the recurring window, its temporary
     * exceptions and the computed future. A separate service on purpose — the registry
     * answers who an actor is, this answers when it works — and the ownership rule it
     * applies is the registry's own, not the resource one.
     */
    private final ActorAvailabilityService actorAvailabilityService;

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

    @Operation(summary = "Zoznam actorov", description =
            "Vráti actorov zoradených podľa handle. Voliteľný parameter status filtruje podľa " +
            "'active' | 'paused' | 'archived' (case-insensitive); neplatná hodnota vráti 400. " +
            "Voliteľný parameter projectId (WIKI4AI-224) vráti len actorov priradených k projektu — " +
            "to isté členstvo, čo vypisuje zoznam actorov projektu; neznámy projekt alebo cudzí " +
            "súkromný projekt vráti 404. Oba filtre sa skladajú, poradie podľa handle ostáva.")
    @ApiResponse(responseCode = "200", description = "Zoznam actorov úspešne načítaný")
    @ApiResponse(responseCode = "400", description = "Neplatná hodnota parametra status")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje alebo je súkromný")
    @GetMapping
    public ResponseEntity<List<ActorDTO>> listActors(
            @Parameter(description = "Filter podľa statusu: active | paused | archived")
            @RequestParam(required = false) String status,
            @Parameter(description = "Filter podľa projektu: len actori priradení k projektu")
            @RequestParam(required = false) Long projectId) {
        return ResponseEntity.ok(actorService.listActors(status, projectId, getCurrentUsername()));
    }

    @Operation(summary = "Vytvorenie nového actora", description =
            "Vytvorí actora. Vlastník (ownerUserId) je vždy aktuálny autentifikovaný user. " +
            "handle je povinné a globálne unikátne (normalizované na malé písmená); " +
            "duplicitný handle vráti 409. kind default 'agent', status default 'active'.")
    @ApiResponse(responseCode = "201", description = "Actor úspešne vytvorený")
    @ApiResponse(responseCode = "400", description = "Chýbajúci/neplatný handle, kind alebo status")
    @ApiResponse(responseCode = "409", description = "Actor s rovnakým handle už existuje")
    @PostMapping
    public ResponseEntity<ActorDTO> createActor(@Valid @RequestBody ActorCreateDTO dto) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(actorService.createActor(dto, getCurrentUsername()));
    }

    @Operation(summary = "Kto som (identita volajúceho)", description =
            "Vráti identitu volajúceho: user a — ak token nesie actorId — aj actor vrátane handle a kind. " +
            "Hodnota sa číta výhradne z overeného detailu tokena; body, query parameter ani header sa nečítajú. " +
            "Volajúci bez actora (legacy JWT, token bez actorId) dostane actorId a handle null — nie chybu.")
    @ApiResponse(responseCode = "200", description = "Identita vrátená (aj keď volajúci nemá actor)")
    @ApiResponse(responseCode = "401", description = "Neprihlásený volajúci")
    // Declared BEFORE @GetMapping("/{id}") and matched before it: Spring's path
    // resolution prefers the literal segment over the path variable, so
    // GET /api/v1/actors/whoami never reaches the Long conversion of /{id}.
    @GetMapping("/whoami")
    public ResponseEntity<ActorWhoamiDTO> whoami() {
        return ResponseEntity.ok(actorService.whoami(
                getCurrentUsername(), requestActorResolver.currentIdentity()));
    }

    @Operation(summary = "Detail actora podľa ID", description =
            "Vráti detail jedného actora. Actoria sú zdieľaný register — čítať môže každý autentifikovaný user.")
    @ApiResponse(responseCode = "200", description = "Actor úspešne načítaný")
    @ApiResponse(responseCode = "404", description = "Actor s daným ID neexistuje")
    @GetMapping("/{id}")
    public ResponseEntity<ActorDTO> getActor(
            @Parameter(description = "ID actora") @PathVariable Long id) {
        return ResponseEntity.ok(actorService.getActor(id, getCurrentUsername()));
    }

    @Operation(summary = "Aktualizácia actora", description =
            "Aktualizuje actora. PATCH-like správanie: null polia = bez zmeny. " +
            "Len vlastník alebo ADMIN (inak 403). Premenovanie na handle iného actora vráti 409.")
    @ApiResponse(responseCode = "200", description = "Actor úspešne aktualizovaný")
    @ApiResponse(responseCode = "400", description = "Neplatný handle, kind alebo status")
    @ApiResponse(responseCode = "403", description = "Actor nevlastníš — update len vlastník alebo ADMIN")
    @ApiResponse(responseCode = "404", description = "Actor s daným ID neexistuje")
    @ApiResponse(responseCode = "409", description = "Handle už používa iný actor")
    @PutMapping("/{id}")
    public ResponseEntity<ActorDTO> updateActor(
            @Parameter(description = "ID actora") @PathVariable Long id,
            @Valid @RequestBody ActorUpdateDTO dto) {
        return ResponseEntity.ok(actorService.updateActor(id, dto, getCurrentUsername()));
    }

    @Operation(summary = "Vymazanie actora", description =
            "Vymaže actora. Len vlastník alebo ADMIN (inak 403).")
    @ApiResponse(responseCode = "204", description = "Actor úspešne vymazaný")
    @ApiResponse(responseCode = "403", description = "Actor nevlastníš — delete len vlastník alebo ADMIN")
    @ApiResponse(responseCode = "404", description = "Actor s daným ID neexistuje")
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteActor(
            @Parameter(description = "ID actora") @PathVariable Long id) {
        actorService.deleteActor(id, getCurrentUsername());
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Heartbeat actora", description =
            "Nahlási, že actor je živý. Telom je voliteľné status ('idle' | 'working' | 'busy') a note " +
            "(max 256 znakov); obe polia môžu chýbať. Vlastník actora alebo ADMIN (inak 403). " +
            "Archivovaný actor → 400. Druhé volanie v throttle okne (30 s) nič nezapíše, ale vráti 204 — " +
            "rozhodnutie o throttlingu nie je signál pre klienta. " +
            "WIKI4AI-224: slovo presence možno poslať aj ako state, status má prednosť. 'running' je " +
            "alias 'working' a ukladá sa kanonicky ako 'working' — dva harnessy s rôznym slovom sa " +
            "zhodujú. 'error' a 'offline' sa uložiť nedajú, CHECK z V17 ich nepustí a migrácia je " +
            "rezervovaná; 'offline' server odvodzuje pri čítaní z veku last_seen_at. sessionRef a " +
            "contextUsedPct sa akceptujú a validujú, ale heartbeat ich neukladá — stĺpec " +
            "session_ref patrí runtime profilu (V39) a heartbeat do neho nesiahne.")
    @ApiResponse(responseCode = "204", description = "Heartbeat prijatý (zapisaný alebo preskočený throttle oknom)")
    @ApiResponse(responseCode = "400", description = "Neplatná presence status, note dlhší ako 256 znakov alebo archivovaný actor")
    @ApiResponse(responseCode = "403", description = "Actor nevlastníš — heartbeat len vlastník alebo ADMIN")
    @ApiResponse(responseCode = "404", description = "Actor s daným ID neexistuje")
    @PostMapping("/{id}/heartbeat")
    public ResponseEntity<Void> heartbeat(
            @Parameter(description = "ID actora") @PathVariable Long id,
            @RequestBody(required = false) @Valid ActorHeartbeatDTO dto) {
        actorService.heartbeat(id, dto, getCurrentUsername());
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Hlásenie zdravia agenta", description =
            "WIKI4AI-232: adaptér harnessu nahlási, čo vidí vo vlastnej relácii — " +
            "'turn_error', 'context_usage' (vyžaduje pct 0..100), 'compaction_failed', " +
            "'subagent_failed', 'stuck'. Neznámy event_type vráti 400, ktoré vymenuje " +
            "prípustné hodnoty; chýbajúce pct pri 'context_usage' je tiež 400. Udalosť sa " +
            "perzistuje a odpoveď ju vracia aj s id. Na rozdiel od heartbeatu sa tu " +
            "neškrtí: každá udalosť je samostatné deja-vu a práve zlyhaná kompakcia je tá, " +
            "ktorú by throttle prehltil. Vlastník actora alebo ADMIN (inak 403).")
    @ApiResponse(responseCode = "201", description = "Udalosť uložená a vrátená vrátane id")
    @ApiResponse(responseCode = "400", description = "Chýbajúci/neznámy event_type, chýbajúce pct pri context_usage alebo pct mimo 0..100")
    @ApiResponse(responseCode = "403", description = "Actor nevlastníš — hlásiť môže len vlastník alebo ADMIN")
    @ApiResponse(responseCode = "404", description = "Actor s daným ID neexistuje")
    @PostMapping("/{id}/events")
    public ResponseEntity<ActorEventDTO> recordEvent(
            @Parameter(description = "ID actora") @PathVariable Long id,
            @RequestBody @Valid ActorEventRequestDTO dto) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(actorHealthService.recordEvent(id, dto, getCurrentUsername()));
    }

    @Operation(summary = "Log hlásení zdravia actora", description =
            "WIKI4AI-232: hlásenia jedného actora od najnovšieho. Čítať môže každý " +
            "autentifikovaný user — register agentov je zdieľaný a log zdravia je fakt " +
            "o actorovi, nie tajomstvo. Strážny pes takto odpovedá na otázku, na ktorú " +
            "doteraz musel čítať logy harnessu v kontajneri.")
    @ApiResponse(responseCode = "200", description = "Log hlásení (najnovšie prvé)")
    @ApiResponse(responseCode = "404", description = "Actor s daným ID neexistuje")
    @GetMapping("/{id}/events")
    public ResponseEntity<List<ActorEventDTO>> listEvents(
            @Parameter(description = "ID actora") @PathVariable Long id,
            @Parameter(description = "Stránka (0-based)") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Veľkosť stránky, max 100") @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(actorHealthService.listEvents(id, page, size));
    }

    @Operation(summary = "Upozornenia raised pre agenta", description =
            "WIKI4AI-232: upozornenia, ktoré pravidlá vypustili z hlásení zdravia " +
            "(context_high, compaction_repeated), od najnovšieho. Detail obsahuje aj " +
            "odporúčanie, čo robiť — zámerne v sebe, nie v tabuľke navyše, lebo odporúčanie, " +
            "ktoré si musí čitateľ domyslieť, sa preskočí. Externé kanály (WIKI4AI-233) z tohto " +
            "záznamu čítajú neskôr. Čítať môže každý autentifikovaný user.")
    @ApiResponse(responseCode = "200", description = "Zoznam upozornení (najnovšie prvé)")
    @ApiResponse(responseCode = "404", description = "Actor s daným ID neexistuje")
    @GetMapping("/{id}/alerts")
    public ResponseEntity<List<ActorAlertDTO>> listAlerts(
            @Parameter(description = "ID actora") @PathVariable Long id,
            @Parameter(description = "Stránka (0-based)") @RequestParam(defaultValue = "0") int page,
            @Parameter(description = "Veľkosť stránky, max 100") @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(actorHealthService.listAlerts(id, page, size));
    }

    @Operation(summary = "Kill switch: revokovať všetky tokeny actora", description =
            "WIKI4AI-137: nastaví revoked_at na všetky tokeny daného actora naraz a evictne "
                    + "validačnú cache každého z nich — znefunkční teda aj tokeny, ktoré práve "
                    + "slúžia z cache. Riadky zostávajú v DB pre audit. Vlastník actora alebo "
                    + "ADMIN, inak 404 (API nepotvrdí, že actor existuje). Idempotentné: druhé "
                    + "volanie je opäť 204 a mení už nulu riadkov.")
    @ApiResponse(responseCode = "204", description = "Všetky tokeny actora revokované")
    @ApiResponse(responseCode = "404", description = "Actor neexistuje alebo nepatrí tebe")
    @ApiResponse(responseCode = "401", description = "Neprihlásený volajúci")
    @DeleteMapping("/{id}/tokens")
    public ResponseEntity<Void> revokeActorTokens(
            @Parameter(description = "ID actora") @PathVariable Long id) {
        apiTokenService.revokeActorTokens(id, getCurrentUsername());
        return ResponseEntity.noContent().build();
    }

    // ── Availability of an actor (WIKI4AI-251 MR2) ────────────────────────────
    //
    // The actor half of what /api/v1/resources/{key}/availability does, answered by the
    // same calculator. Strictly additive: no existing endpoint of this controller reads
    // or writes any of it, and an actor with no availability row behaves exactly as it
    // did before this section existed.

    @Operation(summary = "Dostupnosť actora", description =
            "Rekurentné okno agenta (days/from/to/tz) — plán, nie prítomnosť. "
                    + "lastSeenAt/presenceStatus (WIKI4AI-224) meria či agent odpovedá "
                    + "teraz; toto je vyhlásenie ktoré hodiny agent pracuje. Oboje môže "
                    + "platí naraz a nič sa z ničoho neodvodzuje. "
                    + "Bez plánu → 200 s configured=false, čo znamená nonstop (nie "
                    + "nedostupný); 404 je len neexistujúci actor.")
    @ApiResponse(responseCode = "200", description = "Plán načítaný (aj konfigurovaný)")
    @ApiResponse(responseCode = "401", description = "Neprihlásený volajúci")
    @ApiResponse(responseCode = "404", description = "Actor s daným ID neexistuje")
    @GetMapping("/{id}/availability")
    public ResponseEntity<ActorAvailabilityDTO> getAvailability(
            @Parameter(description = "ID actora") @PathVariable Long id) {
        return ResponseEntity.ok(actorAvailabilityService.get(id));
    }

    @Operation(summary = "Nastaviť dostupnosť actora", description =
            "PUT nahradí celý plán. days = 'mon-fri' / 'mon,wed,fri' / 'all', "
                    + "from/to = HH:mm (to < from znamená nočnú smenu), tz = IANA zóna. "
                    + "from == to → 400. Vlastník actora, ADMIN user alebo token so scope "
                    + "'admin' — inak 403. Agent si owný plán môže nastaviť sám.")
    @ApiResponse(responseCode = "200", description = "Plán nastavený")
    @ApiResponse(responseCode = "400", description = "Neplatné days, from, to alebo tz")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je vlastník ani ADMIN")
    @ApiResponse(responseCode = "404", description = "Actor neexistuje")
    @PutMapping("/{id}/availability")
    public ResponseEntity<ActorAvailabilityDTO> setAvailability(
            @Parameter(description = "ID actora") @PathVariable Long id,
            @RequestBody ActorAvailabilityRequestDTO request) {
        return ResponseEntity.ok(
                actorAvailabilityService.set(id, request, getCurrentUsername()));
    }

    @Operation(summary = "Dočasná výnimka z okna actora", description =
            "Dočasne vypne (mode='off') alebo zapne (mode='on') dostupnosť na okno "
                    + "from..to. mode je povinný — bez neho by zabudnutý smer znamenal 'on'. "
                    + "from voliteľné (default Clock), to alebo until (povinné, musia súhlasiť). "
                    + "to <= from → 400. Prekryv výnimiek rozhoduje tá created posledná. "
                    + "Vlastník actora, ADMIN user alebo admin scope.")
    @ApiResponse(responseCode = "201", description = "Výnimka vytvorená")
    @ApiResponse(responseCode = "400", description = "Neplatný mode, to alebo from")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je vlastník ani ADMIN")
    @ApiResponse(responseCode = "404", description = "Actor neexistuje")
    @PostMapping("/{id}/override")
    public ResponseEntity<ActorOverrideDTO> addOverride(
            @Parameter(description = "ID actora") @PathVariable Long id,
            @RequestBody ActorOverrideRequestDTO request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(actorAvailabilityService.addOverride(id, request, getCurrentUsername()));
    }

    @Operation(summary = "Ďalšie zmeny dostupnosti actora", description =
            "Vypočítaná budúcnosť: aktuálny stav (state, inWindow, scheduledOff, reason) a "
                    + "prechody open/close s ich časom v UTC aj v zóne plánu. "
                    + "To isté čo GET /api/v1/resources/{key}/schedule/next pre zdroj — "
                    + "rovnaká aritmetika, rovné slová. Agent si tu vidí blížiaci sa "
                    + "koniec okna skôr, než claim vráti 409 WINDOW_CLOSING "
                    + "(wiki4ai.availability.window-closing-minutes). "
                    + "transitions = počet prechodov (default 7, max 20), mimo rozsahu → 400.")
    @ApiResponse(responseCode = "200", description = "Plán vypočítaný")
    @ApiResponse(responseCode = "400", description = "transitions mimo rozsahu 1..20")
    @ApiResponse(responseCode = "401", description = "Neprihlásený volajúci")
    @ApiResponse(responseCode = "404", description = "Actor neexistuje")
    @GetMapping("/{id}/schedule/next")
    public ResponseEntity<ActorScheduleDTO> getSchedule(
            @Parameter(description = "ID actora") @PathVariable Long id,
            @Parameter(description = "Počet ďalších prechodov (1..20)")
            @RequestParam(name = "transitions", required = false) Integer transitions) {
        return ResponseEntity.ok(actorAvailabilityService.schedule(id, transitions));
    }
}
