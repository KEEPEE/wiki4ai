package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Response view of one temporary exception to an actor's availability
 * (WIKI4AI-251 MR2). Same two-fact split as {@code ResourceOverrideDTO}:
 *
 * <ul>
 *   <li>{@code mode} — the direction the exception states ({@code on} / {@code off}),
 *       which is what the effective window and therefore the claim gate read;</li>
 *   <li>{@code status} — whether the row is still a live exception ({@code open}) or has
 *       been closed out ({@code closed}). MR2 has no operation that closes a row, so
 *       every row reads {@code open}; a window expires by comparison with {@code toAt}.</li>
 * </ul>
 *
 * <p>{@code active} answers "is this override deciding anything at the instant the
 * schedule was evaluated" — true while {@code fromAt <= now < toAt}. An expired override
 * stays in the response as history; it is not deleted and it is not applied.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorOverrideDTO {

    private Long id;

    private Long actorId;

    /** The actor's handle — echoed so a batch response is self-describing. */
    private String actorHandle;

    private LocalDateTime fromAt;

    private LocalDateTime toAt;

    /** {@code on} or {@code off} — the direction this window states. */
    private String mode;

    /** {@code open} or {@code closed} — activity of the row, never its direction. */
    private String status;

    private String note;

    /** Whether the evaluated instant falls inside this window. */
    private Boolean active;

    private LocalDateTime createdAt;

    /** WIKI4AI-221: {@code fromAt} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getFromAtUtc() {
        return Times.utc(this.fromAt);
    }

    /** WIKI4AI-221: {@code toAt} with an explicit zone — also its expiry. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getToAtUtc() {
        return Times.utc(this.toAt);
    }

    /** WIKI4AI-221: {@code createdAt} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }
}
