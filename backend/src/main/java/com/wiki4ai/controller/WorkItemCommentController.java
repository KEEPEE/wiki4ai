package com.wiki4ai.controller;

import com.wiki4ai.dto.CommentRetractRequestDTO;
import com.wiki4ai.dto.WorkItemCommentDTO;
import com.wiki4ai.dto.WorkItemCommentRequestDTO;
import com.wiki4ai.service.WorkItemCommentContract;
import com.wiki4ai.service.WorkItemCommentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

/**
 * The comment endpoints of WIKI4AI-148: {@code POST} and {@code GET} on
 * {@code /api/v1/work-items/{id}/comments}.
 *
 * <h2>No PUT, no PATCH, no DELETE — and retract is not an edit</h2>
 * There is no PUT, no PATCH and no DELETE here, and that is a rule of the story, not
 * an omission: a comment is a statement somebody made at a moment, and the discussion
 * of a work item is only worth reading later if nothing in it was edited after the
 * fact. The absence is backed by three other layers — every mutating method of
 * {@code WorkItemCommentRepository} throws, {@code WorkItemComment}'s
 * {@code @PreUpdate} / {@code @PreRemove} throw, and V22 installs a BEFORE UPDATE
 * trigger — so "the API has no such endpoint" is the visible half of a rule the
 * application and the schema enforce as well. A PUT added here later would fail at
 * three places before it could write anything.
 * <p>
 * The {@code POST .../retract} of WIKI4AI-217 does not break that rule: it is a
 * {@code POST} that appends a retraction comment, and the retracted row is never
 * written to. What changes is what readers derive from the append-only stream.
 * <p>
 * A controller of its own rather than more methods on {@code WorkItemController}, for
 * the same reason {@code WorkItemEventsController} is one: {@code WorkItemControllerTest}
 * is a {@code @WebMvcTest} slice that mocks {@code WorkItemService} and nothing else,
 * and giving that controller a second collaborator would fail its context before any
 * assertion ran — and editing somebody else's test to fix that is not this story's to
 * do. The routes do not collide: {@code /api/v1/work-items/{id}} and
 * {@code /api/v1/work-items/{id}/comments} are different paths and Spring picks the
 * more specific one. SecurityConfig needs no change — both fall under
 * {@code anyRequest().authenticated()}.
 * <p>
 * The controller authorizes nothing of its own and validates nothing of its own:
 * ownership (foreign private → 404, foreign public → 403), the required fields (400)
 * and the per-kind payload contracts (422) are decided in
 * {@code WorkItemCommentService} and translated to statuses by
 * {@code GlobalExceptionHandler}. No parameter of any endpoint names an actor —
 * {@code authorActorId} in a body has no field to land on and is dropped.
 * <p>
 * Pagination follows the contract the timeline and documents endpoints already use:
 * {@code page} 0-indexed, {@code size} default 50 clamped to 1..100, response is a
 * Spring {@code Page}.
 * <p>
 * WIKI4AI-151 added one parameter to the read, {@code needs_human}, and no endpoint: at
 * the time the two methods above were still the only two. It is a filter over the
 * {@code payload} of {@code blocker} comments, and it is a read only — nothing here
 * notifies anybody, and nothing here runs on a timer. wiki4ai records that a blocker
 * needs a human and makes
 * that findable; telling a human is not this API's job and no part of WIKI4AI-151 does
 * it.
 * <p>
 * WIKI4AI-243 added no endpoint either, and that is the point. The card asked for a way
 * to correct a comment; a comment is immutable (the class comment of
 * {@code WorkItemComment} lists the four layers that enforce it), so the correction is
 * a new append-only comment carrying the payload key {@code supersedes_comment_id}, and
 * the read reports the fact on the replaced comment as the added {@code supersededBy}
 * field. Ownership (only the author of the target may supersede it) is enforced in
 * {@code WorkItemCommentService}. The POST response may additionally carry an advisory
 * {@code warnings} list — traces of a failed shell command substitution in the body —
 * which never rejects the write. Both fields are null-and-omitted when unused, so every
 * response shape that existed before is byte-for-byte unchanged.
 * <p>
 * WIKI4AI-248 added the third method: {@code GET .../comments/{commentId}}. It is the
 * target read of a comment id — the read an agent holding an id from an inbox item, from
 * {@code supersededBy} or from {@code retractedBy} was missing, and whose absence sent a
 * director to a helper script. It is not about truncation: the list never truncated these
 * bodies (measured on 3 000- and 5 043-character comments), and this endpoint does not
 * pretend otherwise. It returns the same {@code WorkItemCommentDTO} a list entry is,
 * through the same service conversion and the same derived fields, and it stands in the
 * same access door as the list, so the two reads cannot disagree about who may see a
 * comment. A comment of another work item answers with the 404 sentence of a comment that
 * does not exist, which is what keeps this from becoming an oracle for whether somebody
 * else's private discussion holds a given id.
 */
@RestController
@RequestMapping("/api/v1/work-items")
@RequiredArgsConstructor
@Tag(name = "Work item comments", description = "Nemenné komentáre work itemu s kontraktmi per kind (WIKI4AI-148, 149)")
public class WorkItemCommentController {

    private final WorkItemCommentService workItemCommentService;

    /**
     * Current authenticated username from the SecurityContext, "anonymous" when
     * there is none — the same convention every other controller here uses, and the
     * value the services map to "no user".
     */
    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Pridať komentár", description =
            "Append-only komentár k work itemu. kind: "
                    + WorkItemCommentContract.KIND_LIST_DESCRIPTION + ". "
                    + "author_actor_id sa berie výhradne z credentialu — authorActorId v tele requestu je ignorovaný. "
                    + "Kontrakt payloadu per kind vynucuje server: result → where, next, artifacts[]; "
                    + "blocker → blocking, needs_human(boolean); handoff → to_handle(active actor), context; "
                    + "decision → what, why, applies_to; review → verdict(ok | ok-with-notes | blocker), "
                    + "voliteľný change_id; question → blocking(boolean), deadline(ISO 8601), "
                    + "default_if_no_answer. "
                    + "WIKI4AI-240: kind approval_request → host, command, reason, risk, rollback, "
                    + "verification (voliteľný kľúč patch) — žiadosť o zmenu na hostiteľovi. Tajné "
                    + "hodnoty do payload nepíš, referencia je napr. id vault entry. Kľúče "
                    + "approval_request_comment_id/approval_outcome ručne nepíš (422) — píše ich len "
                    + "POST .../approvals/{requestId}/decision. "
                    + "WIKI4AI-243: payload môže niesť kľúč supersedes_comment_id — komentár tým nahradzuje "
                    + "vlastný starší komentár toho istého itemu (len autor nahradzuje, inak 403; neexistujúci "
                    + "ale cudzí cieľ → 422). Nahradzovaný komentár dostane pri čítaní pole supersededBy. "
                    + "WIKI4AI-245: ten istý koncept má aj pole supersedes[] (viac cieľov naraz, bez pravidla "
                    + "autora) — neexistujúci alebo cudzí cieľ → 422 ROVNAKÝM pravidlom, zdieľaným s kľúčom "
                    + "vyššie; inbox vyfiltruje nahradzenú položku bez ohľadu na to, ktorý z oboch kľúčov ju "
                    + "menuje. Ďalšie kľúče hygieny inboxu: expires_at (ISO 8601) a resets_queue (boolean) — "
                    + "nečitateľná hodnota takéhoto kľúča → 400 menujúca kľúč. "
                    + "Odpoveď POST môže niesť varovné pole warnings (stopy po zlyhanej shell substitúcii v tele) "
                    + "— varovanie nikdy neodmieta zápis. "
                    + "Chýbajúci body → 400. Neznámy kind → 400. Porušenie kontraktu payloadu → 422.")
    @ApiResponse(responseCode = "201", description = "Komentár zapísaný")
    @ApiResponse(responseCode = "400", description = "Chýbajúci body alebo neznámy kind")
    @ApiResponse(responseCode = "403", description = "Cudzí public projekt, alebo credential bez actora")
    @ApiResponse(responseCode = "404", description = "Work item neexistuje alebo je v cudzom súkromnom projekte")
    @ApiResponse(responseCode = "422", description = "Payload nezodpovedá kontraktu kindu")
    @PostMapping("/{id}/comments")
    public ResponseEntity<WorkItemCommentDTO> addComment(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Parameter(description = "kind, body a voliteľný payload") @RequestBody WorkItemCommentRequestDTO dto) {

        WorkItemCommentDTO created = workItemCommentService.create(id, dto, getCurrentUsername());

        // Location names the collection the comment was appended to, not
        // /comments/{id}. WIKI4AI-248 added that single-comment read, so the route
        // exists now — and the header still points at the collection, because this
        // value is an existing response field of an existing endpoint and D-85 does
        // not let a later story rewrite it. A caller that wants the one comment has
        // a documented way to ask for it; a caller that parsed Location to build a
        // URL keeps getting the URL it got before.
        return ResponseEntity
                .created(URI.create("/api/v1/work-items/" + id + "/comments"))
                .body(created);
    }

    @Operation(summary = "Komentáre work itemu", description =
            "Vráti komentáre jedného work itemu, chronologicky (created_at ASC, id ASC). "
                    + "Stránkované: page (0-indexed), size (default 50, max 100). "
                    + "Filter kind (" + WorkItemCommentContract.KIND_LIST_DESCRIPTION + "). "
                    + "Filter needs_human=true|false platí pre kind=blocker — číta sa z payloadu, nie zo stĺpca; "
                    + "v kombinácii s iným kindom je výsledok prázdna stránka. Neplatná hodnota needs_human → 400. "
                    + "Cudzí súkromný projekt → 404. Cudzí public projekt → 403 (rovnako ako timeline).")
    @ApiResponse(responseCode = "200", description = "Komentáre načítané")
    @ApiResponse(responseCode = "400", description = "Neznámy filter kind alebo neplatná hodnota needs_human")
    @ApiResponse(responseCode = "403", description = "Item je vo verejnom projekte, v ktorom nemáš rolu")
    @ApiResponse(responseCode = "404", description = "Work item neexistuje alebo je v cudzom súkromnom projekte")
    @GetMapping("/{id}/comments")
    public ResponseEntity<Page<WorkItemCommentDTO>> listComments(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Parameter(description = "Číslo stránky (0-indexed, default 0)")
            @RequestParam(required = false, defaultValue = "0") int page,
            @Parameter(description = "Veľkosť stránky (default 50, max 100)")
            @RequestParam(required = false, defaultValue = "50") int size,
            @Parameter(description = "Filtrovať podľa kindu ("
                    + WorkItemCommentContract.KIND_LIST_DESCRIPTION + ")")
            @RequestParam(required = false) String kind,
            @Parameter(description = "Filtrovať blocker komentáre podľa payload.needs_human (true | false). "
                    + "Iný kind ako blocker → prázdna stránka. Neplatná hodnota → 400.")
            @RequestParam(name = "needs_human", required = false) String needsHuman) {

        return ResponseEntity.ok(workItemCommentService.list(id, kind, needsHuman, page, size,
                getCurrentUsername()));
    }

    @Operation(summary = "Jeden komentár work itemu", description =
            "WIKI4AI-248: cieľové čítanie jedného komentára. Vráti TEN ISTÝ DTO ako položka "
                    + "zoznamu vyššie — celé body aj celý payload, plus odvodené polia "
                    + "(supersededBy, retracted/retractedBy/retractionReason, approvalStatus). "
                    + "Nie je to o veľkosti: zoznam telá nekráti. Je to o adresovaní — agent, "
                    + "ktorý drží id komentára (z inboxu, zo supersededBy, z retractedBy), ho "
                    + "prečíta jedným volaním bez stránkovania a bez externého skriptu. "
                    + "Prístupové práva sú presne práva zoznamu komentárov. "
                    + "Komentár iného work itemu → 404 ROVNAKO ako neexistujúci (rovnaká veta, "
                    + "aby toto API nebolo oracle na existenciu cudzích komentárov). "
                    + "Cudzí súkromný projekt → 404. Cudzí public projekt → 403.")
    @ApiResponse(responseCode = "200", description = "Komentár načítaný celý")
    @ApiResponse(responseCode = "403", description = "Item je vo verejnom projekte, v ktorom nemáš rolu")
    @ApiResponse(responseCode = "404", description =
            "Komentár neexistuje, nie je na tomto iteme, alebo item neexistuje / je v cudzom súkromnom projekte")
    @GetMapping("/{id}/comments/{commentId}")
    public ResponseEntity<WorkItemCommentDTO> getComment(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Parameter(description = "ID komentára") @PathVariable Long commentId) {

        return ResponseEntity.ok(workItemCommentService.get(id, commentId, getCurrentUsername()));
    }

    @Operation(summary = "Stiahnuť komentár (retract)", description =
            "WIKI4AI-217: označí komentár za stiahnutý. Komentár je nemenný — tento endpoint "
                    + "nikdy neupravuje ani nemaže jeho riadok. Append-only pridá retrakčný komentár "
                    + "(kind=note, payload kľúč retracts_comment_id + reason) a čítanie potom "
                    + "odvodzuje na stiahnutom komentári polia retracted=true, retractedBy, "
                    + "retractionReason. Stiahnutý komentár zmizne z inbox streamov (agenti ho "
                    + "ďalej nečítajú), ale v audite a v GET komentárov zostáva. "
                    + "Smie ho stiahnuť autor komentára alebo ADMIN user; iný volajúci → 403. "
                    + "Neexistujúci komentár (alebo komentár iného itemu, než hovorí cesta) → 404. "
                    + "Chýbajúci/prázdny reason → 400. Opakovaný retract je idempotentný: vráti "
                    + "tú istú stiahnutú odpoveď bez druhého auditného záznamu.")
    @ApiResponse(responseCode = "200", description = "Stiahnuté (po prvýkrát aj opakovaně) — komentár s retracted: true")
    @ApiResponse(responseCode = "400", description = "Chýbajúci alebo prázdny reason")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je autor komentára ani ADMIN, alebo credential bez actora")
    @ApiResponse(responseCode = "404", description = "Komentár neexistuje, nie je na tomto iteme, alebo item je v cudzom súkromnom projekte")
    @PostMapping("/{id}/comments/{commentId}/retract")
    public ResponseEntity<WorkItemCommentDTO> retractComment(
            @Parameter(description = "ID work itemu") @PathVariable Long id,
            @Parameter(description = "ID komentára, ktorý sa sťahuje") @PathVariable Long commentId,
            @Parameter(description = "Dôvod stiahnutia: {\"reason\": \"...\"}")
            @RequestBody CommentRetractRequestDTO dto) {

        // 200, not 201: the resource the caller addressed is the comment being
        // retracted, and after this call it is that comment — annotated. The
        // retraction comment this appends is the audit of the act, not the thing the
        // request was about; POST-returns-201 belongs to create, which does create
        // the addressed resource.
        return ResponseEntity.ok(workItemCommentService.retract(id, commentId,
                dto == null ? null : dto.getReason(), getCurrentUsername()));
    }
}
