package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Response view of a {@code Reservation} (WIKI4AI-155..157).
 * <p>
 * {@code resourceKey} is carried alongside {@code resourceId} on purpose: the reservation
 * endpoints are addressed by key, and a client that read {@code /resources/{key}/reservations}
 * should not have to look the resource up again by id to know what it is looking at.
 * <p>
 * {@code releasedAt == null} means the holding is live. A released row is returned rather
 * than hidden, because "what did this resource hold, and when did it end" is the audit
 * question the ledger exists to answer.
 * <p>
 * All three time fields are {@link LocalDateTime} (TIMESTAMP without time zone in V25,
 * SPEC rule 11b).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReservationDTO {

    private Long id;

    private Long resourceId;

    /** The key the caller used to reach this reservation. */
    private String resourceKey;

    /** The actor that holds it, resolved from the verified credential. */
    private Long actorId;

    /** The work item it is held for, when the caller named one. */
    private Long workItemId;

    private Integer slots;

    private String reason;

    private LocalDateTime expiresAt;

    /** Null while the holding is live. Omitted from the JSON when null. */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private LocalDateTime releasedAt;

    private LocalDateTime createdAt;

    /**
     * WIKI4AI-221: ten istý okamih ako {@code expiresAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getExpiresAtUtc() {
        return Times.utc(this.expiresAt);
    }

    /**
     * WIKI4AI-221: ten istý okamih ako {@code releasedAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getReleasedAtUtc() {
        return Times.utc(this.releasedAt);
    }

    /**
     * WIKI4AI-221: ten istý okamih ako {@code createdAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

}
