package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * Data Transfer Object for one entry of the project event feed (WIKI4AI-222).
 * Response item of {@code GET /api/v1/projects/{id}/events}.
 * <p>
 * One shape covers both streams of the feed. {@code stream} says which append-only
 * table the row came from — {@code event} for {@code work_item_events} (claim,
 * renew, reap, status, created, deleted, ci, review), {@code comment} for
 * {@code work_item_comments} (comment, handoff, decision). {@code kind} is the
 * event name of the first and the comment kind of the second; the two vocabularies
 * are disjoint per stream and are never merged into one enum, because they are
 * facts of two different tables (V21 and V22).
 * <p>
 * <b>Who caused it vs. who it happened to.</b> {@code actorHandle} names the
 * doer. For the two events the lease reaper produces ({@code lease_expired},
 * {@code stale_claim_cleared}) the doer is not a registry actor at all — the
 * sweep runs on a timer and carries no credential — so the feed names the doer
 * {@code system/reaper} and moves the actor the row attributes (the one whose
 * lease or claim was lost) to {@code subjectActorId} / {@code subjectActorHandle}.
 * The stored event row is not changed by this: its {@code actor_id} stays the
 * actor the inbox stream 4 (WIKI4AI-152) filters by. The mapping is a projection
 * of the feed, decided in memory.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Jeden zaznam projektoveho feedu udalosti (WIKI4AI-222)")
public class ProjectEventDTO {

    /** Handle the feed shows for the two reaper-produced events. */
    public static final String SYSTEM_REAPER = "system/reaper";

    @Schema(description = "Id riadku v prislusnej tabulke; per-stream, nie globalne", example = "42")
    private Long id;

    @Schema(description = "'event' (work_item_events) | 'comment' (work_item_comments)")
    private String stream;

    @Schema(description = "Work item, ktoreho sa udalost tyka")
    private Long workItemId;

    @Schema(description = "Titulok work itemu")
    private String workItemTitle;

    @Schema(description = "Nazov eventu ('claimed', 'lease_expired', ...) alebo kind komentara ('handoff', ...)")
    private String kind;

    @Schema(description = "Actor, ktory udalost sposobil; 'system/reaper' pre reap; null ked nema volajuceho")
    private String actorHandle;

    @Schema(description = "Len pre reap eventy: actor, ktoremu reaper vzal lease/claim")
    private Long subjectActorId;

    @Schema(description = "Len pre reap eventy: handle toho isteho aktora")
    private String subjectActorHandle;

    @Schema(description = "Len pre 'handoff': komu bol handoff adresovany (decoded to_handle)")
    private String toHandle;

    @Schema(description = "Telo komentara; null pre eventy")
    private String body;

    @Schema(description = "Stav pred zmenou; null pre 'created' a pre komentare")
    private String fromStatus;

    @Schema(description = "Stav po zmene; null pre 'deleted' a pre komentare")
    private String toStatus;

    @Schema(description = "JSON detaily, dekodovane z ulozeneho TEXTu; null ked prazdne/nespravne")
    private Map<String, Object> payload;

    @Schema(description = "Kedy sa udalost stala")
    private LocalDateTime createdAt;

    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "createdAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }
}
