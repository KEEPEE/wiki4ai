package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/**
 * The per-actor throughput of one project inside a time window (WIKI4AI-247).
 *
 * <h2>What a row is, and what it is not</h2>
 * One row per actor that did anything in the window, plus one {@code actorId = null}
 * row for work no event could attribute to an actor. Every number is derived from
 * {@code work_item_events} (V21) and {@code work_item_changes} (V30) — the two
 * append-only/mirrored tables the card names as its base. Nothing is stored for this
 * endpoint: there is no counter, no snapshot, no migration. The window is part of the
 * answer because a throughput number without its window is not a measurement.
 *
 * <h2>Durations are double seconds</h2>
 * Same convention as {@link ActorMetricsDTO}: the events carry microsecond timestamps
 * and rounding them to whole seconds would make the report tidy and lie about the
 * resolution of the data.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProjectThroughputResponseDTO {

    /** The only grouping the card asks for; the parameter exists so a later grouping is additive. */
    public static final String GROUP_ACTOR = "actor";

    private Long projectId;

    /** The window the numbers were computed over, as the service resolved it. */
    private LocalDateTime from;
    private LocalDateTime to;

    /** Always {@link #GROUP_ACTOR} today; echoed so a client can assert what it got. */
    private String group;

    /** One row per actor, ordered by actor id with the unattributed row last. */
    private List<Row> rows;

    /** The same numbers summed over all rows — the one-call daily report of the AC. */
    private Totals totals;

    /**
     * {@code from} as ISO 8601 with {@code Z} (WIKI4AI-221). Derived, not a field:
     * the window bounds come from the same {@code LocalDateTime} values the naive
     * fields carry, and {@link Times#utc} is the one place in this codebase that
     * states those values are UTC — the columns are {@code TIMESTAMP WITHOUT TIME
     * ZONE} and everything written into them is UTC.
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "from ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getFromUtc() {
        return Times.utc(this.from);
    }

    /** {@code to} as ISO 8601 with {@code Z} (WIKI4AI-221) — same source, same rule. */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "to ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getToUtc() {
        return Times.utc(this.to);
    }

    /** One actor's throughput row. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class Row {

        /** Null on the unattributed row: work no event names an actor for. */
        private Long actorId;

        /** The actor's handle, or null on the unattributed row. */
        private String actorHandle;

        /** Transitions into {@code done} this actor caused inside the window. */
        private long closedItems;

        /**
         * Changes (MRs) mirrored as {@code merged} in {@code work_item_changes} whose
         * work item belongs to the project and whose merge was <em>observed</em> inside
         * the window (WIKI4AI-262: the row has no {@code mergedAt} column, so
         * {@code updated_at} — the moment the mirror last moved the row — is the only
         * timestamp the trail carries; a change whose observation falls outside the
         * window is not counted). Attributed to the actor who last claimed that item,
         * else to the actor who last closed it, else to the unattributed row — the
         * holder view. The author view is {@link #mergedMrsAuthored}.
         */
        private long mergedMrs;

        /**
         * The same merged changes counted by <em>who registered them</em> — the actor
         * of the {@code review_requested} event that names the change (WIKI4AI-262).
         * The trail persists no merge actor (V30 has no actor column and the mirror
         * records no caller), so this is the closest author-side attribution the data
         * supports; where it diverges from {@link #mergedMrs}, the MR was held by one
         * actor and registered by another.
         */
        private long mergedMrsAuthored;

        /**
         * Merged changes counted in {@link #mergedMrs} whose <em>registration</em>
         * predates the window while their merge observation falls inside it — the
         * population where a retroactively mirrored MR could masquerade as work of
         * this window (WIKI4AI-262). A candidate flag, not a verdict: the trail
         * cannot prove when the provider actually merged.
         */
        private long mergedMrsLateMirror;

        /** Samples behind {@link #claimToDoneMedianSeconds} — every cycle measured in this window. */
        private long claimToDoneSamples;

        /**
         * Samples of at least {@value com.wiki4ai.service.ProjectThroughputService#RELIABLE_SAMPLE_MIN_SECONDS}
         * seconds — the ones behind {@link #claimToDoneMedianSeconds} (WIKI4AI-262).
         */
        private long claimToDoneReliableSamples;

        /**
         * Samples shorter than 60 seconds: a claim made moments before {@code done}
         * measures the transition, not the work. They are counted here and excluded
         * from the median — a median that silently averaged a 1.4 s sample would be a
         * number nobody could trust (the incident of WIKI4AI-262).
         */
        private long claimToDoneUnreliableSamples;

        /**
         * Median work time over this actor's <em>reliable</em> samples, in seconds;
         * null when there is none. Work time runs from the first activity of the
         * cycle — the claim, a transition into {@code running}, a comment the actor
         * wrote, or a change the actor registered, whichever came first — to the
         * {@code done} transition, not from the claim alone (WIKI4AI-262: an agent
         * that claims only at the end still worked). Null rather than 0: a zero would
         * claim a finished cycle of zero length where none was observed.
         */
        private Double claimToDoneMedianSeconds;

        /**
         * Seconds inside the window in which this actor held at least one item
         * (a hold opened by {@code claimed}, closed by release, reap, or a transition
         * out of {@code claimed}/{@code running}) — overlapping holds counted once.
         */
        private double activeSeconds;

        /**
         * Seconds inside the window in which this actor's <em>effective availability
         * window</em> was open (recurring schedule plus overrides; falling back to the
         * windows of the resources the actor held reservations on, and to the whole
         * window when neither exists) — WIKI4AI-262.
         */
        private double availableSeconds;

        /**
         * Window seconds that are neither {@link #activeSeconds} nor outside the
         * actor's availability: inside {@link #availableSeconds}, the actor held no
         * lease and ran no session on any item of the project for this long.
         */
        private double idleSeconds;

        /**
         * Window seconds outside this actor's effective availability window
         * (WIKI4AI-262): a machine switched off per its schedule is offline, not idle.
         * Idle seconds a director could act on and offline seconds she could not were
         * the same number before this field existed, and the incident report was
         * written from that number.
         */
        private double offlineSeconds;
    }

    /** Sum of the rows; the median is over all reliable samples of all rows together. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class Totals {

        private long actorCount;
        private long closedItems;
        private long mergedMrs;
        private long mergedMrsAuthored;
        private long mergedMrsLateMirror;
        private long claimToDoneSamples;
        private long claimToDoneReliableSamples;
        private long claimToDoneUnreliableSamples;
        private Double claimToDoneMedianSeconds;
        private double idleSeconds;
        private double offlineSeconds;
    }
}
