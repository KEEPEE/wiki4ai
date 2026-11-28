package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * One future flip of an actor's availability (WIKI4AI-251 MR2) — the actor sibling of
 * {@code ResourceTransitionDTO}, computed by the same calculator.
 *
 * <p>Three renderings of the same instant, for the same reason as the resource case: the
 * question "when" has three legitimate answers and picking one makes agents guess.
 * <ul>
 *   <li>{@code at} / {@code atUtc} — the instant, UTC (WIKI4AI-221 pair);</li>
 *   <li>{@code atLocal} — the same instant as wall clock in the actor's availability
 *       zone, the form a schedule is written in and the only one that shows a DST shift
 *       for what it is.</li>
 * </ul>
 *
 * <p>For an agent this row is the one worth acting on: it is the moment the claim gate
 * starts refusing new work, and the moment the {@code window_closing} inbox item is
 * talking about.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorTransitionDTO {

    /** The instant of the flip, UTC (naive field, TIMESTAMP convention). */
    private LocalDateTime at;

    /** {@code open} — the actor becomes available. {@code close} — they stop being. */
    private String kind;

    /** {@code schedule} or {@code override}. */
    private String source;

    /** Wall clock of the flip in the actor's availability zone, ISO 8601 with offset. */
    private String atLocal;

    /** The override's note when {@code source} is {@code override}, else null. */
    private String note;

    /** WIKI4AI-221: {@code at} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getAtUtc() {
        return Times.utc(this.at);
    }
}
