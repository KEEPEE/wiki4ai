package com.wiki4ai.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of POST /api/v1/actors/{id}/events (WIKI4AI-232), sent by the harness
 * adapter — the only party that can see its own session dying.
 *
 * <p>The card writes the contract as {@code context_usage {pct}}; {@code pct} is that
 * number, flat on the body rather than nested in a payload object, because it is the
 * only payload field anything computes with and nesting would buy nothing but a second
 * schema in the OpenAPI surface.
 *
 * <p>{@code eventType} is validated in the service, not by an annotation: an unknown
 * value has to come back as a message naming the values that do exist, and a
 * {@code @Pattern} regex cannot say that.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorEventRequestDTO {

    /**
     * One of {@code turn_error | context_usage | compaction_failed | subagent_failed |
     * stuck}. Required; an unknown word is a 400 that lists the allowed ones.
     */
    @Size(max = 32, message = "Event type must be at most 32 characters")
    private String eventType;

    /**
     * Percent of the context window in use, 0..100 — the {@code pct} of the card.
     * Required for {@code context_usage}, optional otherwise. Out of range is a 400
     * from Bean Validation; absent where required is a 400 from the service, which
     * knows which type asked for it.
     */
    @Min(value = 0, message = "Context usage must be at least 0")
    @Max(value = 100, message = "Context usage must be at most 100")
    private Integer pct;

    /** Optional free-text what happened, for the reader. Max 512 characters. */
    @Size(max = 512, message = "Event detail must be at most 512 characters")
    private String detail;

    /**
     * Optional reference of the harness session the report belongs to — the same
     * reference the runtime profile (V39) carries, so reports of one session group.
     */
    @Size(max = 128, message = "Session reference must be at most 128 characters")
    private String sessionRef;
}
