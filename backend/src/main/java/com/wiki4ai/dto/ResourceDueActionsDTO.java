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
 * The body of {@code GET /api/v1/resources/due-actions} (WIKI4AI-251 MR2) — the list of
 * actions an adapter has to run around the instant it asked about.
 *
 * <h2>The answer carries the question it answered</h2>
 * {@code now} and {@code windowMinutes} are echoed because the caller did not always
 * supply them: the default is the server's clock, and an adapter polling from a laptop
 * whose clock drifts needs to know which instant the server answered for. Without it,
 * "no actions due" is ambiguous between "nothing is scheduled" and "we looked at
 * different moments".
 *
 * <h2>An empty list is a real answer</h2>
 * It means no declared action has its boundary inside the window. It does not mean the
 * feature is off, and it is not an error — the adapter's job is to keep asking.
 *
 * <h2>The band, not only its half-width (WIKI4AI-257)</h2>
 * {@code windowMinutes} alone describes a symmetric band, and the band stopped being
 * symmetric the moment {@code since} existed: an adapter that runs every five minutes
 * asks for everything since its previous run, which reaches further into the past than
 * into the future. {@code windowStart} and {@code windowEnd} are therefore the band
 * actually swept, and {@code sinceCapped} says when the server refused to reach as far
 * back as asked. A caller cannot re-derive either of them, because the cap is the
 * server's setting and not its own — and an adapter that does not know it was capped
 * would report "nothing was due" for boundaries it was never shown.
 *
 * <p>The band is published with the {@code …Utc} twins below, like every other instant on
 * this API (WIKI4AI-221): the naive fields are UTC by convention but carry no {@code Z},
 * and a band whose bounds the reader has to interpret is precisely the ambiguity this
 * field exists to remove.
 *
 * <h2>What wiki is not doing</h2>
 * Nothing here has been executed, and nothing here says it was. This endpoint is the
 * publish half of a declaration; the execute half belongs to an adapter that wiki never
 * calls.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceDueActionsDTO {

    /** The instant the query was answered for, UTC (naive field, TIMESTAMP convention). */
    private LocalDateTime now;

    /** Half-width of the boundary window actually applied, in minutes. */
    private Integer windowMinutes;

    /**
     * Start of the band actually swept, UTC (WIKI4AI-257). {@code now - windowMinutes}
     * when the caller asked plainly; as far back as {@code since} allowed when it did not.
     */
    private LocalDateTime windowStart;

    /** End of the band actually swept, UTC — {@code now + windowMinutes}. */
    private LocalDateTime windowEnd;

    /**
     * WIKI4AI-257: true when {@code since} reached further back than the server's lookback
     * cap and the sweep started at the cap instead. Null when {@code since} was not given.
     * Not a warning to swallow: boundaries older than the cap are never going to be
     * offered by this endpoint, and an adapter that treats them as "nothing was due" would
     * be silently dropping a wake-up or a power-off.
     */
    private Boolean sinceCapped;

    /** Actions whose boundary falls inside {@code [now - windowMinutes, now + windowMinutes]}. */
    private List<ResourceDueActionDTO> actions;

    /** WIKI4AI-221: {@code now} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getNowUtc() {
        return Times.utc(this.now);
    }

    /**
     * WIKI4AI-221/257: {@code windowStart} with an explicit zone. The band is the answer to
     * "what did you actually look at", so it is the field an adapter logs and compares
     * against its own cursor; a value without {@code Z} there invites the very
     * host-clock-vs-server confusion that {@code since} is meant to survive.
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getWindowStartUtc() {
        return Times.utc(this.windowStart);
    }

    /** WIKI4AI-221/257: {@code windowEnd} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getWindowEndUtc() {
        return Times.utc(this.windowEnd);
    }
}
