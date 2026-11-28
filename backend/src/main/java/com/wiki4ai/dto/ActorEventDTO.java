package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Response representation of one stored health report (WIKI4AI-232).
 * <p>
 * Returned by POST /api/v1/actors/{id}/events (the row that was written, with its id)
 * and by GET /api/v1/actors/{id}/events (the log, newest first).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorEventDTO {

    private Long id;

    /** The actor whose harness reported it — taken from the path, never from the body. */
    private Long actorId;

    /** One of the five types of V41. */
    private String eventType;

    /**
     * Percent of the context window in use, or null when the report did not state one.
     * Null is not 0: "not measured" and "empty context" are different facts.
     */
    private Integer pct;

    /** Free-text what happened, or null. */
    private String detail;

    /** The harness session this report belongs to, or null. */
    private String sessionRef;

    private LocalDateTime createdAt;

    /**
     * Ten istý okamih ako {@code createdAt}, ale s explicitnou zónou — WIKI4AI-221.
     * Strážca {@code DtoTimeZoneGuardTests} vyžaduje dvojníka pri každom novom
     * naivnom časovom poli, takže toto pole nie je voliteľné.
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }
}
