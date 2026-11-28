package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Response view of an actor's availability schedule (WIKI4AI-251 MR2). The sibling of
 * {@code ResourceAvailabilityDTO} with the same fields and the same meanings — one
 * calculator answers both questions, so both answers are spelled the same way.
 *
 * <h2>{@code configured=false} is a fact, not a missing thing</h2>
 * An actor with no schedule answers 200 with {@code configured=false} and null
 * {@code days}/{@code from}/{@code to}/{@code tz}. It is not a 404: 404 here means the
 * actor does not exist. And it is not "never available" — an actor without a schedule is
 * available around the clock, which is exactly why the claim gate does not fire for them.
 *
 * <h2>This is not presence</h2>
 * {@code lastSeenAt} / {@code presenceStatus} answer "is this agent answering right now".
 * This answers "in which hours is this agent scheduled to work". Both are true at once
 * and neither is derived from the other.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorAvailabilityDTO {

    private Long actorId;

    /** The actor's handle — echoed so a batch response is self-describing. */
    private String actorHandle;

    /** False when the actor has no schedule; the schedule fields are then null. */
    private Boolean configured;

    private String days;

    /** Wall-clock open in {@code tz}, canonical {@code HH:mm}. */
    private String from;

    /** Wall-clock close in {@code tz}, exclusive. Before {@code from} means it crosses midnight. */
    private String to;

    /** IANA zone id the window is read in. */
    private String tz;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** WIKI4AI-221: the same instant as {@code createdAt}, with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

    /** WIKI4AI-221: the same instant as {@code updatedAt}, with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getUpdatedAtUtc() {
        return Times.utc(this.updatedAt);
    }
}
