package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * DTO for API token responses.
 * Contains the generated access token and metadata (name, expiration).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class TokenResponseDTO {

    /** The generated JWT access token string */
    private String accessToken;

    /** The name of this token (for user identification) */
    private String name;

    /**
     * Expiration of the token. Since WIKI4AI-254 a token minted through
     * {@code POST /auth/token/named} always carries one; a null value only ever
     * describes a legacy row created before that card.
     */
    private LocalDateTime expiresAt;

    /** When the token was created */
    private LocalDateTime createdAt;

    /** Internal ID of this API token in the database */
    private Long tokenId;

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
