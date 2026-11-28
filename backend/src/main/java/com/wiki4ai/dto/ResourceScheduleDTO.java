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
 * The computed future of one resource (WIKI4AI-251 MR1) — the answer to "is it up now,
 * and when does that change".
 *
 * <h2>Two fields, because there are two different questions</h2>
 * <ul>
 *   <li>{@code state} — the verdict in force at {@code at}, in the card's four-word
 *       dictionary: {@code available} (in window, nothing overriding),
 *       {@code scheduled_off} (out of window, nothing overriding),
 *       {@code override_on} (an override covering {@code at} says open),
 *       {@code override_off} (an override covering {@code at} says closed). An active
 *       override names the state; only without one does the recurring window get to.</li>
 *   <li>{@code inWindow} and {@code scheduledOff} — the boolean mirrors of what the
 *       <em>window</em> says, kept additive next to the dictionary: {@code inWindow} is
 *       true inside the effective window, {@code scheduledOff} is its negation. The
 *       booleans answer "what does the window say", {@code state} answers "what is in
 *       force", and {@code activeOverride} names the override that decided it when one
 *       does.</li>
 * </ul>
 * {@code scheduledOff} is a <b>derived</b> verdict. It is not {@code offline}, and this
 * API never reports {@code offline}: nothing here probes a host, opens a port or runs an
 * agent heartbeat. "Planned down" and "actually down" are different facts; MR1 knows only
 * the first, and MR2's adapter is what could ever know the second.
 * <p>
 * {@code reason} names what decided the current verdict — {@code schedule},
 * {@code override} or {@code not_configured} — so a caller never has to infer which rule
 * is in force from the absence of another field.
 *
 * <h2>No schedule is not "never available"</h2>
 * A resource with no availability row is available around the clock: that is the state
 * every resource was in before this story existed, and a schedule is an added constraint,
 * not a precondition. Such a resource answers {@code configured=false},
 * {@code state=available}, {@code scheduledOff=false}, {@code reason=not_configured}, and
 * its {@code transitions} list contains only override flips.
 *
 * <h2>{@code transitions} is a horizon, not a promise</h2>
 * The list holds at most {@code limit} flips, computed over a bounded horizon. An empty
 * list means "no flip inside the horizon", which for a configured resource is
 * indistinguishable from "always open" — which is why {@code configured} and
 * {@code state} are the fields to branch on, not the length of this list.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceScheduleDTO {

    private String resourceKey;

    /** False when the resource has no availability row — available around the clock. */
    private Boolean configured;

    private String days;

    private String from;

    private String to;

    private String tz;

    /** The instant this schedule was evaluated at, UTC. */
    private LocalDateTime at;

    /**
     * The verdict in force at {@code at}: {@code available}, {@code scheduled_off},
     * {@code override_on} or {@code override_off}. An active override names it; without
     * one the recurring window does.
     */
    private String state;

    /** Boolean mirror of "the effective window is open at {@code at}". */
    private Boolean inWindow;

    /** Boolean mirror of {@code !inWindow}. Never means {@code offline}. */
    private Boolean scheduledOff;

    /** What decided the verdict: {@code schedule}, {@code override} or {@code not_configured}. */
    private String reason;

    /** The override covering {@code at}, newest first, or null when none does. */
    private ResourceOverrideDTO activeOverride;

    private List<ResourceTransitionDTO> transitions;

    /** WIKI4AI-221: {@code at} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getAtUtc() {
        return Times.utc(this.at);
    }
}
