package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/**
 * The computed future of one actor (WIKI4AI-251 MR2) — the actor sibling of
 * {@code ResourceScheduleDTO}, produced by the same calculator with the same four-word
 * state dictionary.
 *
 * <h2>Why an agent should read this about itself</h2>
 * The claim gate refuses a claim whose window ends inside
 * {@code wiki4ai.availability.window-closing-minutes} with 409 {@code WINDOW_CLOSING}.
 * This endpoint is how an agent sees that threshold coming <em>before</em> it is
 * refused: {@code transitions} names the next {@code close}, and the gate's threshold is
 * the same configured number. Reading it is the difference between planning around a
 * boundary and being told about one.
 *
 * <h2>{@code configured=false} is not "never available"</h2>
 * An actor with no availability row is available around the clock — the state every
 * actor was in before this story existed, and the reason the gate does not fire for
 * them. Such an actor answers {@code configured=false}, {@code state=available},
 * {@code scheduledOff=false}, {@code reason=not_configured}, and {@code transitions}
 * holds only override flips.
 *
 * <h2>This is a plan, not a presence reading</h2>
 * {@code scheduledOff} is derived from a schedule. It is not {@code offline} and this
 * API never says {@code offline} about an agent: presence is
 * {@code lastSeenAt}/{@code presenceStatus}, a different fact from a different source.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorScheduleDTO {

    private Long actorId;

    /** The actor's handle — echoed so a batch response is self-describing. */
    private String actorHandle;

    /** False when the actor has no availability row — available around the clock. */
    private Boolean configured;

    private String days;

    private String from;

    private String to;

    private String tz;

    /** The instant this schedule was evaluated at, UTC. */
    private LocalDateTime at;

    /**
     * The verdict in force at {@code at}: {@code available}, {@code scheduled_off},
     * {@code override_on} or {@code override_off}.
     */
    private String state;

    /** Boolean mirror of "the effective window is open at {@code at}". */
    private Boolean inWindow;

    /** Boolean mirror of {@code !inWindow}. Never means {@code offline}. */
    private Boolean scheduledOff;

    /** What decided the verdict: {@code schedule}, {@code override} or {@code not_configured}. */
    private String reason;

    /** The override covering {@code at}, newest first, or null when none does. */
    private ActorOverrideDTO activeOverride;

    private List<ActorTransitionDTO> transitions;

    /** WIKI4AI-221: {@code at} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getAtUtc() {
        return Times.utc(this.at);
    }
}
