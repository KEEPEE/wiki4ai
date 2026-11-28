package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.wiki4ai.service.WorkItemCommentContract;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Response payload of the comment endpoints (WIKI4AI-148):
 * {@code POST /api/v1/work-items/{id}/comments} and
 * {@code GET /api/v1/work-items/{id}/comments}.
 * <p>
 * Manual conversion — this project does not use MapStruct (SPEC rule 13).
 *
 * <h2>There is no {@code updatedAt}</h2>
 * Not omitted for tidiness: the column does not exist (V22). A comment is immutable,
 * so there is no later moment to report, and a DTO field with no column behind it
 * would be a promise the schema cannot keep.
 *
 * <h2>{@code authorActorId} is a fact, not an input</h2>
 * It is the actor the credential named when the comment was written. It cannot be
 * chosen by the caller, and it is not re-resolved at read time.
 *
 * <h2>{@code payload}</h2>
 * The stored JSON TEXT parsed back into a {@code Map<String,Object>} — the mirror of
 * the request DTO, and the same arrangement {@code work_items.labels} uses between its
 * TEXT column and its {@code List<String>} DTO. Null for a comment that carries no
 * payload.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Jeden komentár work itemu (nemenný)")
public class WorkItemCommentDTO {

    private Long id;

    @Schema(description = "Work item, ktorého sa komentár týka")
    private Long workItemId;

    @Schema(description = "Actor, ktorý komentár napísal — z overeného credentialu, nikdy z tela requestu")
    private Long authorActorId;

    @Schema(description = WorkItemCommentContract.KIND_LIST_DESCRIPTION)
    private String kind;

    @Schema(description = "Text komentára")
    private String body;

    @Schema(description = "Štruktúrované detaily kindu; null pre komentár bez payloadu")
    private Map<String, Object> payload;

    @Schema(description = "Kedy bol komentár napísan. Nie je tu updated_at: komentár je nemenný.")
    private LocalDateTime createdAt;

    /**
     * Set on a {@code decision} that answers a {@code question}: the id of the question
     * it answers. Derived by the service from the payload key of the same name, so the
     * request shape does not grow a new field and the storage stays indexable
     * (WIKI4AI-246). Null otherwise, and therefore absent from the JSON.
     */
    private Long answersQuestionId;

    /**
     * WIKI4AI-263: príznak nastavený **len v odpovedi POST** na {@code question}, ktorého
     * {@code default_if_no_answer} obsahuje výkon, ktorý by po uplynutí deadline mohol
     * obísť pravidlo projektu (merge na prísnej ceste, deploy, zmena na hostiteľovi).
     * Incident 2026-11-24: otázka 1290 mala default „M1 zlúči BE !64 sám (fast lane)“ a
     * default obišiel review prísnej cesty (D-47). Systém default nemaže ani neodmieta —
     * to rozhoduje človek; tento príznak hovorie strojovi, že varovanie v {@code warnings}
     * bolo o tomto poli. Null inokedy, teda neprítomné v JSON všetkých ostatných čítaní
     * ({@code NON_NULL}), presne ako {@code warnings}.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Default otázky obsahuje merge/deploy/zmenu na hostiteľovi — "
                    + "vyžaduje súhlas s pravidlom projektu (WIKI4AI-263); len v odpovedi POST na question")
    private Boolean defaultRequiresPolicy;

    /**
     * WIKI4AI-243: id komentára, ktorý tento komentár nahradil (supersede), alebo null.
     * Pribúda **vedľa** existujúcich polí a trieda má {@code NON_NULL}: komentár, ktorý
     * nikto nenahradil, má v JSON presne tie isté polia ako pred touto kartou.
     * <p>
     * Nie je to stĺpec: komentár je nemenný (V22, štyri vrstvy stráže v
     * {@code WorkItemComment}), takže sa nikam nepíše žiadne {@code updated_at} ani
     * {@code replaced_by}. Príznak je odvodený od nahradzujúceho komentára — ten je
     * bežný append-only záznam s payload kľúčom {@code supersedes_comment_id} a čítanie
     * ho spojí s nahradzovaným.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Id komentára, ktorý tento komentár nahradil (WIKI4AI-243); null/neprítomné, ak nebol nahradený")
    private Long supersededBy;

    /**
     * WIKI4AI-243: varovania vyhodnotená pri zápise — momentne stopy po zlyhanej shell
     * command substitution (pozri {@code CommentSubstitutionWarnings}). Nastavuje sa iba
     * v odpovedi {@code POST}; pri čítaní je vždy null, takže GET odpovede ostávajú
     * bez zmeny. Varovanie nikdy neodmieta zápis: komentár sa uloží presne ako prišiel.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Varovania k telu komentára pri zápise (stopy po zlyhanej substitúcii), WIKI4AI-243; nastavené len v odpovedi POST")
    private List<String> warnings;

    /**
     * WIKI4AI-217: true ak bol komentár stiahnutý (retract). Pribúda **vedľa**
     * existujúcich polí a trieda má {@code NON_NULL}: komentár, ktorý nikto
     * nestiahol, nemá v JSON žiadne z troch nových polí — odpoveď GET je
     * byte-for-byte tá istá ako pred touto kartou (D-85).
     * <p>
     * Nie je to stĺpec a nie je to UPDATE riadku: komentár je nemenný (WIKI4AI-148,
     * štyri vrstvy stráže). Stiahnutie je append-only komentár s payload kľúčom
     * {@code retracts_comment_id} (nadväznosť na konvenciu {@code supersedes_comment_id}
     * z WIKI4AI-243) a príznak sa odvodzuje pri čítaní. Stiahnutý komentár zostáva
     * v audite — mizne len z inbox streamu.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Pravda, ak bol komentár stiahnutý (WIKI4AI-217); neprítomné, ak nie je")
    private Boolean retracted;

    /**
     * WIKI4AI-217: id komentára, ktorý toto stiahnutie zaznamenal (append-only
     * retrakčný komentár). Neprítomné, ak komentár nie je stiahnutý.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Id retrakčného komentára (WIKI4AI-217); neprítomné, ak komentár nie je stiahnutý")
    private Long retractedBy;

    /**
     * WIKI4AI-217: dôvod stiahnutia, uložený v payloadre retrakčného komentára.
     * Neprítomné, ak komentár nie je stiahnutý.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Dôvod stiahnutia komentára (WIKI4AI-217); neprítomné, ak komentár nie je stiahnutý")
    private String retractionReason;

    /**
     * WIKI4AI-229: stav rozhodnutia v registri — {@code current} (platí dnes) alebo
     * {@code superseded} (nahradené nástupcom). Nastavuje sa **len** na endpointe
     * {@code GET /work-items/{id}/decisions}; bežné GET komentárov toto pole nikdy
     * neobsadí, takže jeho JSON ostáva byte-identické (D-85, {@code NON_NULL}).
     * Rozhodnutie „zrušené“ (retract) sa na tomto endpointe neobjavuje vôbec —
     * mizne z neho, a v audite komentárov zostáva s poliami WIKI4AI-217.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Stav rozhodnutia v registri: current | superseded (WIKI4AI-229); len na /decisions endpointe")
    private String decisionStatus;

    /**
     * WIKI4AI-229: id rozhodnutia, ktoré toto rozhodnutie nahradilo — prítomné len pri
     * {@code decisionStatus = superseded}. Nástupca je decision komentár s payload
     * kľúčom {@code supersedes_decision_id}; vzťah sa derivuje pri čítaní, nikam sa
     * nepíše (komentáre sú nemenné, WIKI4AI-148).
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Id nástupcu, ktorý toto rozhodnutie nahradil (WIKI4AI-229); neprítomné, ak je rozhodnutie platné")
    private Long supersededByDecision;

    /**
     * WIKI4AI-240: stav žiadosti o schválenie zmeny na hostovi — {@code pending}
     * (rozhodnutie ešte neprišlo), {@code approved} alebo {@code denied}. Nastavuje sa
     * len na komentároch kind {@code approval_request}; ostatné kindy pole nemajú
     * ({@code NON_NULL}, D-85). Stav sa derivuje pri čítaní z decision komentára,
     * ktorý nesie payload kľúč {@code approval_request_comment_id} — komentáre sú
     * nemenné, žiadosť sa nikdy neprepisuje.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Stav approval_request komentára: pending | approved | denied (WIKI4AI-240)")
    private String approvalStatus;

    /**
     * WIKI4AI-240: id decision komentára, ktorý o tejto žiadosti rozhodol — prítomné
     * len pri {@code approved} / {@code denied}. Spolu s autorom a {@code createdAt}
     * tohto komentára je to audit „kto a kedy schválil“ z akceptačného kritéria.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Id rozhodnutia o approval_request (WIKI4AI-240); neprítomné, kým nie je rozhodnuté")
    private Long decisionCommentId;

    /**
     * WIKI4AI-240: dôvod rozhodnutia, uložený v payloadi decision komentára
     * (kľúč {@code why}). Neprítomné, kým nie je rozhodnuté.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Dôvod rozhodnutia o approval_request (WIKI4AI-240); neprítomné, kým nie je rozhodnuté")
    private String decisionReason;

    /**
     * WIKI4AI-238: bolo o žiadosti rozhodnuté automatickou politikou projektu
     * ({@code auto_approval_policy}, V49) namiesto človeka? Nastavuje sa len pri
     * rozhodnutých {@code approval_request} komentároch — {@code true} pre
     * auto-resolved, {@code false} pre ľudské rozhodnutie; čakajúca žiadosť pole
     * nemá ({@code NON_NULL}, D-85). Audit tohto rozhodnutia navyše nesie v payloadi
     * decision komentára kľúče {@code auto_resolved} a {@code policy_rule}.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY,
            description = "Rozhodla automatická politika projektu (WIKI4AI-238); len pri rozhodnutých approval_request")
    private Boolean approvalAutoResolved;

    /**
     * WIKI4AI-221: ten istý okamih ako {@code createdAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "createdAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

}
