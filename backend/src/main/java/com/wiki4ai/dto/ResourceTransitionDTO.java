package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * One future flip of a resource's availability (WIKI4AI-251 MR1) — the answer to "when
 * does it turn on / off next".
 *
 * <p>Three renderings of the same instant, because the question "when" has three
 * legitimate answers and picking one is what makes agents guess:
 * <ul>
 *   <li>{@code at} / {@code atUtc} — the instant, UTC (WIKI4AI-221 pair).</li>
 *   <li>{@code atLocal} — the same instant as wall clock in the resource's availability
 *       zone, e.g. {@code 2026-11-25T21:30+01:00[Europe/Bratislava]}. This is the form a
 *       schedule is written in, and it is the only one of the three that shows a DST
 *       shift for what it is: two windows that both "close at 21:30" are 23 or 25 real
 *       hours apart across a changeover, and the local rendering says so while the UTC
 *       one hides it.</li>
 * </ul>
 *
 * <p>{@code source} says which rule produced the flip: {@code schedule} for the recurring
 * window, {@code override} for a temporary exception. {@code note} carries the override's
 * reason when there is one, so a caller reading "closes at 14:00" can also read why.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceTransitionDTO {

    /** The instant of the flip, UTC (naive field, TIMESTAMP convention). */
    private LocalDateTime at;

    /** {@code open} — the resource becomes available. {@code close} — it stops being. */
    private String kind;

    /** {@code schedule} or {@code override}. */
    private String source;

    /** Wall clock of the flip in the resource's availability zone, ISO 8601 with offset. */
    private String atLocal;

    /** The override's note when {@code source} is {@code override}, else null. */
    private String note;

    /** WIKI4AI-221: {@code at} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getAtUtc() {
        return Times.utc(this.at);
    }
}
