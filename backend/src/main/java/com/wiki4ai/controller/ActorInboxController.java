package com.wiki4ai.controller;

import com.wiki4ai.dto.CheckpointResumeDTO;
import com.wiki4ai.dto.InboxResponseDTO;
import com.wiki4ai.dto.UnseenEventsDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.service.ActorCheckpointService;
import com.wiki4ai.service.ActorInboxService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * HTTP layer of the actor inbox (WIKI4AI-152) and its unseen-event marker (WIKI4AI-153).
 *
 * <pre>
 * GET  /api/v1/actors/{id}/inbox?cursor=&amp;limit=
 * GET  /api/v1/actors/{id}/inbox/unseen
 * POST /api/v1/actors/{id}/inbox/mark-seen        {"eventId": 123}   (body optional)
 * POST /api/v1/actors/{id}/inbox/mark-seen        {"before": "&lt;ISO&gt; | &lt;cursor&gt;"}  (WIKI4AI-245)
 * </pre>
 *
 * <h2>This class contains no rule</h2>
 * SPEC rule 7. Who may read an inbox, what a cursor means, which events count as "an item
 * slipped away", which handoffs count as a mention, what the marker may be advanced to — all
 * of it is in {@link ActorInboxService}, once. What is here is the shape of the request and
 * the shape of the answer, and one deliberate detail:
 * <p>
 * {@code limit} is bound as an {@link Integer} and nothing more. A value that is not a number
 * is therefore rejected by Spring's own argument resolution and answered by the existing
 * {@code GlobalExceptionHandler#handleTypeMismatch} as a 400 naming the parameter —
 * {@code "Invalid value for parameter 'limit'"} — which is what the AC of WIKI4AI-152 asks
 * for and is one less hand-written parse in a project that already maps that exception.
 * A number outside 1..50 is a 400 from the service. Both paths name 'limit'.
 *
 * <h2>Why the cursor is a string the client returns, not something it builds</h2>
 * The cursor of WIKI4AI-152 is per-stream: four keyset positions, one per stream, because a
 * single number cannot advance four independent id sequences without skipping or repeating
 * rows. It is opaque for the same reason it is per-stream — a client that assembled it would
 * have to know the streams, and the streams are this story's decision, not part of the
 * contract. A client stores the string and sends it back. See
 * {@link ActorInboxService} for the encoding and for why it is not merged by id.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/actors")
@RequiredArgsConstructor
public class ActorInboxController {

    private final ActorInboxService actorInboxService;

    /**
     * WIKI4AI-226: the checkpoint resume read. Its rule lives in the service; this is
     * the request shape and the answer shape, like every other door here.
     */
    private final ActorCheckpointService actorCheckpointService;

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

    @Operation(summary = "Inbox aktora", description = """
            osem prudov inboxu jedneho aktora: (1) work itemy, ktore mu patria \
            (assignee), (2) komentare k itemom, ktore vytvoril alebo ktore drzi, \
            (3) mentions — handoff komentare, ktorych payload to_handle je jeho handle, \
            (4) itemy, ktore mu usli (lease_expired, stale_claim_cleared z work_item_events), \
            (5) change eventy (ci_finished, review_requested) a od WIKI4AI-230 aj \
            ready_to_merge na itemoch, ktore vytvoril alebo drzi, \
            (6) eskalacie — otazky s precnutym deadlineom a nerozhodnute approval_requesty \
            projektov, ktorych eskalacna politika menuje tohto aktora (WIKI4AI-246, WIKI4AI-238), \
            (7) window_closing — vypocet, ze okno dostupnosti tohto aktora sa zatvara \
            v prahovej dobe (WIKI4AI-251 MR2; prud bez tabulky, id je epoch druha hranice), \
            (8) vault — granted citania sensitive vault entry (V50/V51) inych agentov \
            toho isteho ownera, projekcia audit logu vault_read_audit (WIKI4AI-151); \
            id polozky je id riadku auditu, ina id-postupnost ako eventy — \
            mark-seen(event id) tento prud nikdy neposunie, len kurzor. \
            Vnutri prudu su polozky zoradene podla monotonne id — to je to, po com ide \
            keyset strankovanie. Napriec prudmi je poradie chronologicke podla created_at, \
            s id len ako tie-break, lebo work_items.id=5 a work_item_comments.id=5 nie su \
            ten isty cas: su to dve nezavisne postupnosti. Kurzor je opaque retazec, ktory \
            klient len vrati — nesie jednu poziciu na prud. limit: default 50, strop 50; \
            0, -1, 51 a ne-cislovna hodnota vratia 400 menujuci 'limit'. \
            WIKI4AI-245: polozka s payload 'expires_at' v minulosti, polozka menuvana v \
            'supersedes' ineho komentara AJ v starsom 'supersedes_comment_id' z WIKI4AI-243 \
            (dva kluce, jeden koncept — citanie akceptuje oba), aj polozka starsia nez \
            direktiva 'resets_queue' \
            od TOHO ISTEGO autora sa nevracaju — v defaultnom spravani, bez parametra. \
            Poradie odpovede je direktivy, potom otazky (kind=question), potom zvysok; \
            dnu skupiny stale chronologicke podla created_at s id ako tie-break. Kurzor to \
            netusi: je per-prud a posuva sa po riadkach precitanych, nie zobrazenych, takze \
            preskupenie nic nevynecha ani neprepne. Odpoved pribudne doplnuje pocet \
            'supersededCount' a 'expiredCount' — pritomne len ked nieco vynechala, ina \
            ma odpoved presne styri kluce ako predtym (D-85).""")
    @ApiResponse(responseCode = "200", description = "Inbox načítaný")
    @ApiResponse(responseCode = "400", description = "Neplatný cursor alebo limit mimo 1..50")
    @ApiResponse(responseCode = "403", description = "Inbox patrí inému actorovi, alebo kredencial menuje actor")
    @ApiResponse(responseCode = "404", description = "Actor neexistuje")
    @GetMapping("/{id}/inbox")
    public ResponseEntity<InboxResponseDTO> getInbox(
            @Parameter(description = "ID aktora, ktorého inbox sa číta") @PathVariable Long id,
            @Parameter(description = "Opačný kurzor z predchádzajúcej stránky; prázdné = prvá stránka")
            @RequestParam(required = false) String cursor,
            @Parameter(description = "Veľkosť stránky PRUDU (default 50, max 50)")
            @RequestParam(required = false) Integer limit) {

        // The access rule is not here: getInbox applies it in the service that owns it.
        return ResponseEntity.ok(actorInboxService.getInbox(id, cursor, limit, getCurrentUsername()));
    }

    @Operation(summary = "Čo pribudlo do inboxu aktora", description = """
            Pocet eventov tohto aktora, kteste este nevidel, a ich id. Meria sa podla \
            actors.last_seen_event_id (V23): event je unseen, ak je jeho id vacsi ako marker. \
            Null marker znamena 'tentho actor este necital inbox' - nie 0 - a vtedy je unseen \
            cely jeho eventovy prud. lastSeenEventId vraca aktualny marker a newestEventId \
            najvyssi id, ktory v prude skutocne existuje; to je strop, pod ktory server \
            ostrihne eventId poslany klientom pri mark-se.""")
    @ApiResponse(responseCode = "200", description = "Unseen eventy načítané")
    @ApiResponse(responseCode = "403", description = "Inbox patrí inému actorovi")
    @ApiResponse(responseCode = "404", description = "Actor neexistuje")
    @GetMapping("/{id}/inbox/unseen")
    public ResponseEntity<UnseenEventsDTO> getUnseen(
            @Parameter(description = "ID aktora") @PathVariable Long id) {

        return ResponseEntity.ok(actorInboxService.getUnseen(id, getCurrentUsername()));
    }

    @Operation(summary = "Checkpoint pre obnovu relácie aktora", description = """
            WIKI4AI-226: najnovsi checkpoint aktora a text pripraveny ako uvodny prompt \
            novej relacie v akomkolvek harnesse. Checkpoint je handoff-komentar s \
            typovanym payload-blockom 'checkpoint' (goal, done[], remaining[], next + \
            volitel'ne in_progress[], open_decisions[], binding_rules[], doc_links[]); \
            ulozeny je cez existujuci POST .../comments, citatel'ny cez existujuce \
            GET .../comments a inbox — ich tvar sa nemeni (D-85). Verzie su id komentarov: \
            kazde ulozenie je novy nemenny riadok, tento endpoint vrati najnovsi. \
            Pristupove pravidlo je inboxove: vlastny actor, alebo ADMIN; kredencial \
            bez actora je 403. Volitel'ny workItemId zuzi hl'adanie na jeden item, len \
            v ramci projektov aktora. GET neposuva kurzor ani seen-marker. \
            404 = actor zatial nema ziadny checkpoint (alebo nie je v scopingovanom iteme).""")
    @ApiResponse(responseCode = "200", description = "Checkpoint a resume text načítané")
    @ApiResponse(responseCode = "403", description = "Checkpoint patrí inému actorovi, alebo kredencial nemenuje actor")
    @ApiResponse(responseCode = "404", description = "Actor neexistuje, alebo nema checkpoint")
    @GetMapping("/{id}/checkpoint-resume")
    public ResponseEntity<CheckpointResumeDTO> getCheckpointResume(
            @Parameter(description = "ID aktora, ktorého checkpoint sa číta") @PathVariable Long id,
            @Parameter(description = "Voliteľné: obmedziť hľadanie na jeden work item")
            @RequestParam(required = false) Long workItemId) {

        return ResponseEntity.ok(actorCheckpointService.resume(id, workItemId, getCurrentUsername()));
    }

    @Operation(summary = "Označit eventy inboxu ako prečítané", description = """
            Posunie marker actors.last_seen_event_id. Hodnotu rozhoduje server, nie klient: \
            eventId z telesa je ostrihny na najvyssi id, ktory v eventovom prude tohto aktora \
            skutocne existuje, takze ziadny volatel nemoze oznacit za precitele eventy, kteste \
            este neexistuju. Marker sa nikdy neposunie spat. Volanie je idempotentne - druhe \
            volanie bez novych eventov nic nezmeni a nie je chyba. Bez telesa oznaci vsetko, \
            co prave existuje. \
            WIKI4AI-245 pribuda volitelne 'before' pre hromadne oznacenie po dlhej pauze: \
            telom moze byt {"before": "<ISO 8601 casove razko>"} — marker pride na najnovsi \
            event tohto aktora napisany PRED tymto okamihom — alebo \
            {"before": "<kurzor>"} s kurzorom, ktory vrátil inbox_poll; vtedy marker pride na \
            najvyssiu poziciu v prude work_item_events, ktorú dane volanie inboxu pokrylo \
            (vacsi z pozicii 'released' a 'events'; kazda dalsia pozicia kurzora menuje riadok \
            inej tabulky — alebo ziaden — a pre marker, ktory je id eventu, nemaju vyznam; \
            to plati aj pre poziciu 'vault' z WIKI4AI-151, ktora je id z vault_read_audit — \
            ina id-postupnost, mark-seen ju nikdy neposunie). Hodnota z 'before' \
            je podrobená rovnakemu ostrihu ako eventId. Ak telo posle eventId aj 'before', \
            **eventId ma prednost a 'before' sa ignoruje** — eventId je starsi kontrakt a \
            ziadny volatel, ktory 'before' neposiela, si nezasluzi, aby sa jeho marker riadil \
            polom, ktory nenapisal. 'before', ktory nie je ani ISO casove razko ani platny \
            kurzor, je 400 menujuce 'before'.""")
    @ApiResponse(responseCode = "204", description = "Marker nastavený (aj keď sa nič nezmenilo)")
    @ApiResponse(responseCode = "400", description = "eventId nie je číslo alebo je záporný; before nie je ISO čas ani kurzor")
    @ApiResponse(responseCode = "403", description = "Inbox patrí inému actorovi")
    @ApiResponse(responseCode = "404", description = "Actor neexistuje")
    @PostMapping("/{id}/inbox/mark-seen")
    public ResponseEntity<Void> markSeen(
            @Parameter(description = "ID aktora") @PathVariable Long id,
            @Parameter(description = "Voliteľné: {\"eventId\": 123} alebo {\"before\": \"<ISO čas>\"|"
                    + "\"<kurzor>\"}; pri oboch má prednosť eventId. Bez telesa = všetko, čo práve existuje.")
            @RequestBody(required = false) Map<String, Object> body) {

        Long requestedEventId = null;
        if (body != null && body.containsKey("eventId")) {
            Object raw = body.get("eventId");
            if (raw == null) {
                requestedEventId = null;
            } else if (raw instanceof Number number) {
                requestedEventId = number.longValue();
            } else {
                throw new BadRequestException("Field 'eventId' must be a number");
            }
        }

        // WIKI4AI-245. Only the shape is checked here — that 'before' is a string and not
        // an object or a number. What that string MEANS (an instant, or a cursor, or
        // neither) is the service's rule, next to the cursor it decodes. And the
        // precedence: eventId is parsed first and wins, so a caller that sends both gets
        // exactly the marker WIKI4AI-153 would have given it.
        String before = null;
        if (body != null && body.get("before") != null) {
            Object rawBefore = body.get("before");
            if (!(rawBefore instanceof String)) {
                throw new BadRequestException("Field 'before' must be an ISO 8601 timestamp"
                        + " or an inbox cursor");
            }
            before = (String) rawBefore;
        }

        actorInboxService.markSeen(id, requestedEventId, before, getCurrentUsername());
        // 204: the call changes a marker and has nothing to report. What the marker now is,
        // and what is still unseen, is what GET .../inbox/unseen is for.
        return ResponseEntity.noContent().build();
    }
}
