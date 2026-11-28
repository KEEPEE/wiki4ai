package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Response payload of POST /api/v1/work-items/{id}/claim (WIKI4AI-141).
 * <p>
 * The claimant needs exactly three things back, and this is the only place the
 * claim token is ever returned: who holds the item ({@code assigneeActorId}),
 * the proof of the claim ({@code claimToken}) and how long it is valid for
 * ({@code leaseExpiresAt}). {@code status} and {@code version} are included so
 * the caller can see the state it just moved the row into without a second read.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Vysledok atomickeho claimu work itemu")
public class WorkItemClaimDTO {

    private Long id;

    /** Always 'claimed' — a claim that produced any other state did not happen. */
    private String status;

    private Long assigneeActorId;

    private String claimToken;

    private LocalDateTime leaseExpiresAt;

    private Integer version;

    private LocalDateTime updatedAt;

    /**
     * WIKI4AI-220: the claim is where the overlap check runs — an actor about to
     * start work is the one who can still steer clear. Each entry names the active
     * item and the touch entries that matched. Absent when nothing overlaps: the
     * claim of a clean item looks exactly as it did before this card.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<String> overlapWarnings;

    /**
     * WIKI4AI-221: ten istý okamih ako {@code leaseExpiresAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "leaseExpiresAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getLeaseExpiresAtUtc() {
        return Times.utc(this.leaseExpiresAt);
    }

    /**
     * WIKI4AI-221: ten istý okamih ako {@code updatedAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "updatedAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getUpdatedAtUtc() {
        return Times.utc(this.updatedAt);
    }

}
