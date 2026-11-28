package com.wiki4ai.controller;

import com.wiki4ai.dto.ResourceAvailabilityDTO;
import com.wiki4ai.dto.ResourceAvailabilityRequestDTO;
import com.wiki4ai.dto.ResourceActionsDTO;
import com.wiki4ai.dto.ResourceActionsRequestDTO;
import com.wiki4ai.dto.ResourceActionResultDTO;
import com.wiki4ai.dto.ResourceActionResultRequestDTO;
import com.wiki4ai.dto.ResourceDTO;
import com.wiki4ai.dto.ResourceDueActionsDTO;
import com.wiki4ai.dto.ResourceOverrideDTO;
import com.wiki4ai.dto.ResourceOverrideRequestDTO;
import com.wiki4ai.dto.ResourceRequestDTO;
import com.wiki4ai.dto.ResourceScheduleDTO;
import com.wiki4ai.dto.ReservationDTO;
import com.wiki4ai.dto.ReservationRequestDTO;
import com.wiki4ai.service.ResourceActionService;
import com.wiki4ai.service.ResourceActionResultService;
import com.wiki4ai.service.ResourceAvailabilityService;
import com.wiki4ai.service.ResourceService;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REST controller for the capacity ledger of WIKI4AI-155..157.
 * <p>
 * The controller authorizes nothing and enforces nothing: access (ADMIN user, an
 * {@code admin}-scope token, or — for the resource-management mutations of WIKI4AI-140 —
 * an {@code admin:resources}-scope token, plus a usable actor for holding capacity), the
 * duplicate key, the capacity race and the release idempotency all live in
 * {@code ResourceService} and are translated to statuses by {@code GlobalExceptionHandler}
 * ({@code IllegalArgumentException} → 409, {@code EntityNotFoundException} → 404,
 * {@code AccessDeniedException} → 403, {@code BadRequestException} → 400). SecurityConfig
 * needs no change: {@code /api/v1/resources/**} and {@code /api/v1/reservations/**} fall
 * under {@code anyRequest().authenticated()} — with the scope ladder of
 * {@code ApiTokenScopeAuthorizationManager}, which lets {@code admin:resources} through
 * the verb gate on exactly the management paths gated here.
 *
 * <h2>Why the path variable is a key and not an id</h2>
 * A resource is addressed by its {@code key} everywhere a client touches capacity —
 * {@code GET|PUT|DELETE /api/v1/resources/{key}} and
 * {@code GET /api/v1/resources/{key}/reservations}. The numeric id is returned in every
 * response, but it is not the name a caller has to know: a client that wants the last
 * runner does not have to look up a row id first. {@code POST /api/v1/reservations/{id}/release}
 * is the one exception, because a reservation is identified by the id its reservation
 * response returned.
 * <p>
 * There is no class-level {@code @RequestMapping}: the release endpoint lives under a
 * different prefix, so every method carries its full path.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Resources", description = "Kapacitné zdroje, ich atómové rezervácie a uvoľňovanie (WIKI4AI-155 až 157)")
public class ResourceController {

    private final ResourceService resourceService;

    /** Availability of the same resources (WIKI4AI-251 MR1) — a separate service, the
     *  same access rule, the same `{key}` addressing. */
    private final ResourceAvailabilityService availabilityService;

    /**
     * Declared actions on the edges of the window and the sweep an adapter polls
     * (WIKI4AI-251 MR2). A separate service because it answers a different question —
     * "what should run at this boundary" — and because the rule that it never executes
     * anything is easier to hold in one class than spread across this controller.
     */
    private final ResourceActionService actionService;

    /**
     * What the adapter reports back about an action it handled (WIKI4AI-251 part E).
     * A third service on the same `{key}` addressing because it is the opposite kind of
     * write: the declaration is an admin decision about a machine, the report is a host
     * stating what it did. Keeping them apart is what keeps the access rules apart —
     * one class that both declared and recorded would eventually let a report declare.
     */
    private final ResourceActionResultService actionResultService;

    /**
     * Current authenticated username from the SecurityContext, "anonymous" when there is
     * none — the convention every other controller here uses, and the value the services
     * map to "no user".
     */
    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Zoznam zdrojov", description =
            "Vráti všetky zdroje a ich aktuálne obsadené sloty. Čítanie ledgera je neobmedzené.")
    @ApiResponse(responseCode = "200", description = "Zoznam načítaný")
    @ApiResponse(responseCode = "401", description = "Neeauthentizovaný volajúci")
    @GetMapping("/api/v1/resources")
    public ResponseEntity<List<ResourceDTO>> listResources() {
        return ResponseEntity.ok(resourceService.list());
    }

    @Operation(summary = "Vytvoriť zdroj", description =
            "Len ADMIN user alebo token so scope 'admin' alebo 'admin:resources' (WIKI4AI-140). Duplicitný key → 409. "
                    + "Neplatný key/name/capacity → 400. capacity nesmie byť menšia ako 1.")
    @ApiResponse(responseCode = "201", description = "Zdroj vytvorený")
    @ApiResponse(responseCode = "400", description = "Neplatný key, name alebo capacity")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je ADMIN a nemá scope 'admin' ani 'admin:resources'")
    @ApiResponse(responseCode = "409", description = "Key už existuje")
    @PostMapping("/api/v1/resources")
    public ResponseEntity<ResourceDTO> createResource(@RequestBody ResourceRequestDTO request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(resourceService.create(request, getCurrentUsername()));
    }

    @Operation(summary = "Zobraziť zdroj", description = "Vráti zdroj podľa kľúča.")
    @ApiResponse(responseCode = "200", description = "Zdroj načítaný")
    @ApiResponse(responseCode = "404", description = "Zdroj s týmto kľúčom neexistuje")
    @GetMapping("/api/v1/resources/{key}")
    public ResponseEntity<ResourceDTO> getResource(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key) {
        return ResponseEntity.ok(resourceService.get(key));
    }

    @Operation(summary = "Upraviť zdroj", description =
            "PATCH sémantika. Len ADMIN user alebo token so scope 'admin' alebo 'admin:resources' (WIKI4AI-140). Duplicitný key → 409. "
                    + "Zníženie capacity pod aktuálne obsadené sloty → 409 (invariant sa nesmie dať porušiť PUT-om).")
    @ApiResponse(responseCode = "200", description = "Zdroj upravený")
    @ApiResponse(responseCode = "400", description = "Neplatná hodnota pola")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je ADMIN a nemá scope 'admin' ani 'admin:resources'")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @ApiResponse(responseCode = "409", description = "Key obsadený alebo capacity pod obsadenými slotmi")
    @PutMapping("/api/v1/resources/{key}")
    public ResponseEntity<ResourceDTO> updateResource(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key,
            @RequestBody ResourceRequestDTO request) {
        return ResponseEntity.ok(resourceService.update(key, request, getCurrentUsername()));
    }

    @Operation(summary = "Zmazať zdroj", description =
            "Len ADMIN user alebo token so scope 'admin' alebo 'admin:resources' (WIKI4AI-140). Zdroj s aktívnymi rezerváciami → 409 "
                    + "(rezervácie sa musia uvoľniť prv, než ledger zmizne). 204 pri úspechu.")
    @ApiResponse(responseCode = "204", description = "Zdroj zmazaný")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je ADMIN a nemá scope 'admin' ani 'admin:resources'")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @ApiResponse(responseCode = "409", description = "Zdroj má aktívne rezervácie")
    @DeleteMapping("/api/v1/resources/{key}")
    public ResponseEntity<Void> deleteResource(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key) {
        resourceService.delete(key, getCurrentUsername());
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Rezervácie zdroja", description =
            "Vráti rezervácie zdroja podľa kľúča — živé aj uvoľnené, newest first. "
                    + "releasedAt = null znamená, že slot je obsadený.")
    @ApiResponse(responseCode = "200", description = "Zoznam načítaný")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @GetMapping("/api/v1/resources/{key}/reservations")
    public ResponseEntity<List<ReservationDTO>> listReservations(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key) {
        return ResponseEntity.ok(resourceService.listReservations(key));
    }

    @Operation(summary = "Rezervovať kapacitu", description =
            "Atómová rezervácia: podmienka je súčasťou jedného UPDATE, preto dva súběžné "
                    + "pokusy o posledný slot nemôžu vyhrať oba. 201 pri úspechu. "
                    + "Zdroj disabled → 409 (správa hovorí 'disabled'), nedostatok kapacity → 409 "
                    + "(správa hovorí 'capacity'). slots <= 0 alebo nečíslo → 400. "
                    + "Bez actora → 403. Neexistujúci zdroj → 404. "
                    + "Telo 409 pre nedostatok kapacity navyše nesie resourceKey, requestedSlots, "
                    + "availableSlots, heldBy[] a until (WIKI4AI-219).")
    @ApiResponse(responseCode = "201", description = "Rezervácia vytvorená")
    @ApiResponse(responseCode = "400", description = "slots nie je kladné celé číslo")
    @ApiResponse(responseCode = "403", description = "Kredential nevymenuje aktora")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @ApiResponse(responseCode = "409", description =
            "Zdroj je vypnutý alebo nemá dostatočnú kapacitu. Vetva 'kapacita' má v tele navyše "
                    + "(WIKI4AI-219): resourceKey, requestedSlots, availableSlots, heldBy[] s "
                    + "{actorId, handle, slots, until} a until. heldBy je POLE — pri kapacite > 1 "
                    + "drží zdroj viac aktérov a menovať jedného by bolo hádanie. until je "
                    + "najneskorší expiresAt živých rezervácií, teda okamih po ktorom je zdroj "
                    + "iste celý voľný; NIE je to okamih, kedy bude voľno pre volajúceho — "
                    + "medzitým môže slot zobrať niekto iný alebo nová rezervácia posunúť "
                    + "obsadenie ďalej. Vetva 'vypnutý zdroj' heldBy nemá: nikto nedrží niečo, "
                    + "čo je vypnuté.")
    @PostMapping("/api/v1/resources/{key}/reserve")
    public ResponseEntity<ReservationDTO> reserve(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key,
            @RequestBody(required = false) ReservationRequestDTO request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(resourceService.reserve(key, request, getCurrentUsername()));
    }

    @Operation(summary = "Uvoľniť rezerváciu", description =
            "Manuálne uvoľnenie. Idempotentné: druhý pokus je 204 bez zmeny a active_slots "
                    + "sa zníži presne raz. Neexistujúca rezervácia → 404.")
    @ApiResponse(responseCode = "204", description = "Uvoľnené (aj keď už bolo uvoľnené skôr)")
    @ApiResponse(responseCode = "403", description = "Rezerváciu vlastní iný actor")
    @ApiResponse(responseCode = "404", description = "Rezervácia neexistuje")
    @PostMapping("/api/v1/reservations/{id}/release")
    public ResponseEntity<Void> release(
            @Parameter(description = "id rezervácie") @PathVariable Long id) {
        resourceService.releaseReservation(id, getCurrentUsername());
        return ResponseEntity.noContent().build();
    }

    // ── Availability (WIKI4AI-251 MR1) ────────────────────────────────────────
    //
    // Addressed by `key` like every other resource path here — the card writes `{id}`,
    // but `{key}` is what a caller of this API already has in hand (see the class
    // Javadoc). Reading is unrestricted, writing needs the same authority as the ledger.

    @Operation(summary = "Dostupnosť zdroja", description =
            "Rekurentné okno dostupnosti (days/from/to/tz). Zdroj bez nastavenia → 200 s "
                    + "configured=false, nie 404: 404 znamená len neexistujúci kľúč. "
                    + "OKná bez nastavenia znamená 'dostupný nonstop'.")
    @ApiResponse(responseCode = "200", description = "Plán vrátený (configured=false, ak nastavený nie je)")
    @ApiResponse(responseCode = "401", description = "Neeauthentizovaný volajúci")
    @ApiResponse(responseCode = "404", description = "Zdroj s týmto kľúčom neexistuje")
    @GetMapping("/api/v1/resources/{key}/availability")
    public ResponseEntity<ResourceAvailabilityDTO> getAvailability(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key) {
        return ResponseEntity.ok(availabilityService.get(key));
    }

    @Operation(summary = "Nastaviť dostupnosť zdroja", description =
            "Celková náhrada plánu (nie patch). Len ADMIN user alebo token so scope 'admin' alebo 'admin:resources' (WIKI4AI-140). "
                    + "days = 'Mon-Fri' / 'Mon,Wed,Fri' / 'Fri-Mon'; from/to = HH:mm v zóne tz "
                    + "(to skôr ako from = okno cez polnoc); tz = IANA id. "
                    + "Neznámy formát ktoréhokoľvek pola → 400 s hlasnou správou menujúcou pole. "
                    + "from == to → 400 (ani okno, ani prechod polnoci).")
    @ApiResponse(responseCode = "200", description = "Plán nastavený")
    @ApiResponse(responseCode = "400", description = "Neplatné days, from, to alebo tz")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je ADMIN a nemá scope 'admin' ani 'admin:resources'")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @PutMapping("/api/v1/resources/{key}/availability")
    public ResponseEntity<ResourceAvailabilityDTO> setAvailability(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key,
            @RequestBody ResourceAvailabilityRequestDTO request) {
        return ResponseEntity.ok(availabilityService.set(key, request, getCurrentUsername()));
    }

    @Operation(summary = "Dočasná výnimka z dostupnosti", description =
            "Absolútne okno s expiráciou: po 'to' sa už neuplatňuje, žiadny reaper. "
                    + "Len ADMIN user alebo token so scope 'admin' alebo 'admin:resources' (WIKI4AI-140). "
                    + "Koniec okna = 'to' alebo 'until' (rovnaké pole; dve rôzne hodnoty → 400). "
                    + "'from' voliteľné, default teraz. Čas s offsetom/Z sa berie ako okamih, "
                    + "naívny date-time sa číta v zóne zdroja (fallback UTC) — 400 to hovorí. "
                    + "mode je POVINNÉ: 'on' (zdroj je v okne dostupný) alebo 'off' "
                    + "(nedostupný, údržba); výnimka prebíja okno oboma smermi. Default "
                    + "neexistuje — chýbajúci alebo neznámy mode je 400. Odpoveď nesie "
                    + "'mode' (smer) a 'status' (otvorená/uzavretá výnimka, MR1 nič "
                    + "nezaviera). Prekryv dvoch výnimiek rozhoduje tá created posledná.")
    @ApiResponse(responseCode = "201", description = "Výnimka vytvorená")
    @ApiResponse(responseCode = "400", description = "Chýbajúci koniec, neplatný formát času, to <= from, chýbajúci alebo neznámy mode")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je ADMIN a nemá scope 'admin' ani 'admin:resources'")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @PostMapping("/api/v1/resources/{key}/override")
    public ResponseEntity<ResourceOverrideDTO> addOverride(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key,
            @RequestBody ResourceOverrideRequestDTO request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(availabilityService.addOverride(key, request, getCurrentUsername()));
    }

    @Operation(summary = "Plán dostupnosti v budúcnosti", description =
            "Vypočítaná budúcnosť: aktuálny odvodený stav a ďalšie "
                    + "prechody zapnutie/vypnutie, s aplikovanými výnimkami. "
                    + "state je slovník karty: 'available' (v okne, bez výnimky), "
                    + "'scheduled_off' (mimo okna, bez výnimky), 'override_on' "
                    + "(aktívna výnimka s mode=on), 'override_off' (aktívna výnimka s "
                    + "mode=off). Smer výnimky číta mode; status jej riadka (open/closed) "
                    + "rozhodovanie nikdy neovplyvňuje. "
                    + "scheduled_off je derived stav 'plánovane vypnuté' — NIE je to 'offline': "
                    + "MR1 nič nemeria ani nevypína, len počíta z plánu. "
                    + "inWindow, scheduledOff a activeOverride zostávajú aditívne. "
                    + "Prekryv výnimiek rozhoduje tá created posledná. "
                    + "transitions = počet prechodov (default 7, max 20), mimo rozsahu → 400.")
    @ApiResponse(responseCode = "200", description = "Plán vypočítaný")
    @ApiResponse(responseCode = "400", description = "transitions mimo rozsahu 1..20")
    @ApiResponse(responseCode = "401", description = "Neeauthentizovaný volajúci")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @GetMapping("/api/v1/resources/{key}/schedule/next")
    public ResponseEntity<ResourceScheduleDTO> getSchedule(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key,
            @Parameter(description = "Počet ďalších prechodov (1..20)")
            @RequestParam(name = "transitions", required = false) Integer transitions) {
        return ResponseEntity.ok(availabilityService.schedule(key, transitions));
    }

    // ── Actions on the edges of the window (WIKI4AI-251 MR2) ──────────────────
    //
    // Wiki stores and publishes these; it never executes one. The adapter that does is a
    // separate piece of software with its own credentials, and this controller is the
    // publish half of that split.
    //
    // `due-actions` is a literal segment among `{key}` patterns. Spring's pattern
    // comparator prefers a literal over a path variable regardless of declaration order,
    // so `GET /api/v1/resources/due-actions` can never be swallowed by
    // `GET /api/v1/resources/{key}` — the same property `whoami` relies on in
    // ActorController, and `ResourceActionsIntegrationTest` asserts it rather than
    // trusting it: a resource literally named "due-actions" would otherwise be the only
    // way to find out.

    @Operation(summary = "Akcie, ktoré má adaptér spustiť práve teraz", description =
            "Pre každý zdroj s oknom a deklarovanou akciou vráti akciu, ktorej hranica "
                    + "(open/close prechod zo schedule/next s aplikovanými výnimkami) "
                    + "spadá do [now-2min, now+2min]. now je voliteľné ISO 8601; bez neho "
                    + "číta server Clock. WIKI4AI-257: `since` posunie spodnú hranicu "
                    + "pásma na posledný beh adaptéra, takže časovač po 5 minútach "
                    + "nezmešká hranicu, ktorá padla medzi dve volania. `since` sa orezáva "
                    + "stropom (default 15 min) a odpoveď vracia `windowStart`/`windowEnd` "
                    + "(konzument číta `windowStartUtc`/`windowEndUtc`, WIKI4AI-221) a "
                    + "`sinceCapped`, aby volajúci videl pásmo, ktoré sa "
                    + "naozaj prevetrilo — inak by vynechaná hranica vyzerala ako "
                    + "„nič nebolo na čas“. Wiki tieto akcie NIKDY nevykonáva — iba ich "
                    + "publikuje pre adaptér. Prázdny zoznam je platná odpoveď.")
    @ApiResponse(responseCode = "200", description = "Sweep hotový (aj prázdny)")
    @ApiResponse(responseCode = "400", description =
            "now alebo since nie je date-time; since je napravo od now (budúce časové raz "
                    + "z state.json = rozdielne hodiny hostiteľa a servera)")
    @ApiResponse(responseCode = "401", description = "Neeauthentizovaný volajúci")
    @GetMapping("/api/v1/resources/due-actions")
    public ResponseEntity<ResourceDueActionsDTO> getDueActions(
            @Parameter(description = "Okamih otázky, ISO 8601 (voliteľné; default Clock)")
            @RequestParam(name = "now", required = false) String now,
            @Parameter(description = "Spodná hranica pásma = okamih posledného behu "
                    + "adaptéra, ISO 8601 (voliteľné; WIKI4AI-257). Server ho oreže "
                    + "stropom wiki4ai.availability.due-lookback-max-minutes a pri zásahu "
                    + "vráti sinceCapped=true.")
            @RequestParam(name = "since", required = false) String since) {
        return ResponseEntity.ok(actionService.dueActions(now, since));
    }

    @Operation(summary = "Deklarované akcie zdroja", description =
            "Obe hrany okna naraz: onStart (otvorenie) a onStop (uzavretie), každá null "
                    + "ak nič nie je deklarované. 200 s dvoma nullmi je normálny stav — "
                    + "404 znamená len že kľúč neexistuje.")
    @ApiResponse(responseCode = "200", description = "Akcie načítané")
    @ApiResponse(responseCode = "401", description = "Neeauthentizovaný volajúci")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @GetMapping("/api/v1/resources/{key}/actions")
    public ResponseEntity<ResourceActionsDTO> getActions(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key) {
        return ResponseEntity.ok(actionService.get(key));
    }

    @Operation(summary = "Nastaviť akcie zdroja", description =
            "PUT nahradí obe hrany naraz; smer v tele chýbajúci sa ZMAŽE (nie je to patch). "
                    + "Len ADMIN user alebo token so scope 'admin' alebo 'admin:resources' (WIKI4AI-140). Validácia podľa kind: "
                    + "wol → payload.mac (AA:BB:CC:DD:EE:FF), command → payload.host+cmd, "
                    + "webhook → payload.url (http/https). Neplatný kind, chýbajúci alebo "
                    + "neznámy kľúč payloadu, zlý formát → 400 hlasne. Wiki príkaz iba "
                    + "publikuje: adaptér na hostiteľovi smie spustiť iba príkazy z "
                    + "vlastného allowlistu, nie ľubovoľný reťazec z DB.")
    @ApiResponse(responseCode = "200", description = "Akcie nastavené")
    @ApiResponse(responseCode = "400", description = "Neplatný kind alebo payload")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je ADMIN a nemá scope 'admin' ani 'admin:resources'")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @PutMapping("/api/v1/resources/{key}/actions")
    public ResponseEntity<ResourceActionsDTO> setActions(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key,
            @RequestBody ResourceActionsRequestDTO request) {
        return ResponseEntity.ok(actionService.set(key, request, getCurrentUsername()));
    }

    // ── What the adapter says back (WIKI4AI-251 part E) ───────────────────────
    //
    // The declaration says what should happen, the due-actions sweep says when; this is
    // the half that says what did. It is a log written by the adapter and wiki does
    // nothing with it — no code here reads a status and acts on it.
    //
    // Writing a report is NOT an admin operation, deliberately: the adapter holds an
    // ordinary token (the same one it reads due-actions with), and a rule that required
    // admin to report would silence the only component that knows what happened on its
    // host. The asymmetry is the point — an ADMIN declares what a machine should do,
    // the host states what it actually did, and neither can do the other's job here.

    @Operation(summary = "Výsledok akcie, ktorú adaptér vykonal", description =
            "Adaptér potvrdí, čo urobil s akciou, ktorú mu dalo GET /resources/due-actions. "
                    + "Slovník je ten istý ako v due-actions riadku: action on_start|on_stop, "
                    + "kind wol|command|webhook, at je HRANICA (nie čas odoslania). status: "
                    + "ok | failed | skipped_allowlist (príkaz nie je v allowliste adaptéra "
                    + "na tom hostiteľovi — bezpečnostné rozhodnutie hostiteľa, nie chyba) | "
                    + "skipped_duplicate (tá istá hranica už bola spracovaná). detail max "
                    + "500 znakov, adapter voliteľné ID adaptéra. Neznáma hodnota → 400, "
                    + "ktorá vymenuje prípustné. Wiki výsledok iba perzistuje — žiadny kód "
                    + "z neho nadväzuje akciu. Ktokoľvek autentifikovaný: píše ho adaptér, "
                    + "nie admin.")
    @ApiResponse(responseCode = "201", description = "Výsledok uložený a vrátený vrátane id")
    @ApiResponse(responseCode = "400", description = "Chýbajúce alebo neznáme action/kind/status, 'at' nie je date-time, detail dlhší ako 500 znakov")
    @ApiResponse(responseCode = "401", description = "Neeauthentizovaný volajúci")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @PostMapping("/api/v1/resources/{key}/action-results")
    public ResponseEntity<ResourceActionResultDTO> recordActionResult(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key,
            @RequestBody ResourceActionResultRequestDTO request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(actionResultService.record(key, request));
    }

    @Operation(summary = "Posledné výsledky akcií zdroja", description =
            "Výsledky jedného zdroja od najnovšieho — pre UI a ladenie. limit voliteľné "
                    + "(výsledok 20, rozsah 1..100; mimo neho 400 hlasne), lebo táto tabela "
                    + "rastie o riadok na hranicu a zdroj a neobmedzené čítanie nie je "
                    + "podporný vzor. Rovnaká hranica môže mať dva riadky ('ok' a "
                    + "'skipped_duplicate') — je to dôkaz deduplikácie adaptéra, nie "
                    + "duplicita, a UNIQUE kľúč na nej zámerne nie je. Číta ktokoľvek "
                    + "autentifikovaný.")
    @ApiResponse(responseCode = "200", description = "Zoznam výsledkov (najnovšie prvé, aj prázdny)")
    @ApiResponse(responseCode = "400", description = "limit nie je číslo v rozsahu 1..100")
    @ApiResponse(responseCode = "401", description = "Neeauthentizovaný volajúci")
    @ApiResponse(responseCode = "404", description = "Zdroj neexistuje")
    @GetMapping("/api/v1/resources/{key}/action-results")
    public ResponseEntity<List<ResourceActionResultDTO>> getActionResults(
            @Parameter(description = "Kľúč zdroja") @PathVariable String key,
            @Parameter(description = "Počet výsledkov (1..100, výsledok 20)")
            @RequestParam(name = "limit", required = false) String limit) {
        return ResponseEntity.ok(actionResultService.list(key, limit));
    }
}
