package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Data Transfer Object representing an actor (WIKI4AI-131).
 * Used in GET/POST/PUT /api/v1/actors responses. Mirrors the columns of the
 * V15 {@code actors} table.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorDTO {

    private Long id;

    /** Globally unique, normalized (lowercase) handle. */
    private String handle;

    /** Human-friendly name, or null when not set. */
    private String displayName;

    /** 'agent' | 'human' | 'service'. */
    private String kind;

    /** Id of the user who registered the actor; null for system/service actors. */
    private Long ownerUserId;

    /** Optional label for built-in/system actors. */
    private String systemLabel;

    /** Free-form capabilities text. */
    private String capabilities;

    /** Optional callback URL. */
    private String webhookUrl;

    /** Last time this actor was seen; null when never seen. */
    private LocalDateTime lastSeenAt;

    /** 'active' | 'paused' | 'archived'. */
    private String status;

    /** Presence from the last heartbeat: 'idle' | 'working' | 'busy' (WIKI4AI-133). */
    private String presenceStatus;

    /** Optional free-text note sent with the last heartbeat; null when not set. */
    private String presenceNote;

    // ── Runtime profile of the agent (WIKI4AI-224) ────────────────────────────
    // Additive: every field above keeps its name, type and meaning. `harnessType` is
    // free-form — no harness name is encoded here.

    /** What hosts this agent. */
    private String harnessType;

    /** Where this agent answers from; null when not stated. */
    private String endpoint;

    /** Which model the agent drives; null when not stated. */
    private String model;

    /** Context window in tokens; null means "not stated", which is not 0. */
    private Integer contextWindow;

    /** How much concurrent work this agent can hold. Never null: the default is 1. */
    private Integer capacity;

    /** Opaque reference to the live session of that environment; null when not stated. */
    private String sessionRef;

    /**
     * WIKI4AI-224: presence as the API sees it <b>now</b> — the reported value, or
     * {@code offline} when {@code lastSeenAt} is older than
     * {@code presenceStaleMinutes} or absent. Derived on every read and never stored,
     * which is why {@code presenceStatus} next to it stays untouched: one field answers
     * "what did the agent report", the other "how do we see it after the threshold".
     */
    private String presenceEffective;

    /**
     * WIKI4AI-224: the staleness threshold the derivation used, in minutes
     * ({@code wiki4ai.presence.stale-minutes}). Reported, so a caller can tell how
     * old {@code lastHeartbeatAt} must be before {@code offline} flips back.
     */
    private Integer presenceStaleMinutes;

    /**
     * WIKI4AI-224: the last heartbeat — {@code lastSeenAt} under the name the
     * heartbeat endpoint uses. Same instant, new name; {@code lastSeenAt} is not
     * renamed (D-85: existing fields are only ever added to).
     */
    private LocalDateTime lastHeartbeatAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /**
     * WIKI4AI-221: ten istý okamih ako {@code lastSeenAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getLastSeenAtUtc() {
        return Times.utc(this.lastSeenAt);
    }

    /**
     * WIKI4AI-221 / WIKI4AI-224: {@code lastHeartbeatAt} s explicitnou zónou.
     * Nové naivné pole nesmie pribudnúť bez dvojníka — strážca
     * {@code DtoTimeZoneGuardTests} to vyžaduje pri každom časovom poli a
     * {@code lastHeartbeatAt} ním je, hoci je to len druhé meno toho istého okamihu.
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getLastHeartbeatAtUtc() {
        return Times.utc(this.lastHeartbeatAt);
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

    /**
     * WIKI4AI-221: ten istý okamih ako {@code updatedAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getUpdatedAtUtc() {
        return Times.utc(this.updatedAt);
    }

}
