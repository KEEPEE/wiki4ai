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
 * The flow metrics of one project inside a time window (WIKI4AI-270): how long a card
 * waits from claim to merge, how long a question waits for an answer, and how long a
 * review request waits for a review — per actor, with samples, median and p90.
 *
 * <h2>Why the card exists</h2>
 * The flow changes (semi-linear merge, auto-sync of contracts) were made to speed
 * agents up. This DTO is the number that answers whether they did: three waiting
 * times, each with its sample count, its median and its p90, so a director can read
 * "the middle of the distribution moved" and "the tail moved" separately. A metric
 * with no samples is {@code null}, never 0 — a zero would claim a wait of zero
 * length where nothing was observed (the same rule WIKI4AI-262 states for the
 * throughput median).
 *
 * <h2>Nothing is stored (the D-104 rule, kept)</h2>
 * Every number folds over rows the trail already appends: {@code work_item_events}
 * (V21), {@code work_item_comments} (V22, plus the {@code answers_question_id} link
 * of V32) and {@code work_item_changes} (V30). No counter, no snapshot, no migration.
 * The window is part of the answer because a flow number without its window is not
 * a measurement.
 *
 * <h2>Quantiles</h2>
 * The median is the one WIKI4AI-247 uses (mean of the two middle values for an even
 * count). p90 is nearest-rank: over the ascending samples the index is
 * {@code ceil(0.9 * n) - 1}. With five samples the p90 is the largest — a p90 that
 * interpolated between observations would report a wait nobody waited.
 *
 * <h2>Durations are double seconds</h2>
 * Same convention as {@link ProjectThroughputResponseDTO}: the trail carries
 * microsecond timestamps and rounding them would make the report tidy and lie about
 * the resolution of the data.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProjectFlowMetricsResponseDTO {

    /** The only grouping the card asks for; the parameter exists so a later grouping is additive. */
    public static final String GROUP_ACTOR = "actor";

    private Long projectId;

    /** The window the numbers were computed over, as the service resolved it. */
    private LocalDateTime from;
    private LocalDateTime to;

    /** Always {@link #GROUP_ACTOR} today; echoed so a client can assert what it got. */
    private String group;

    /** One row per actor whose samples landed in the window, ordered by actor id with the unattributed row last. */
    private List<Row> rows;

    /** The same numbers summed over all rows; the quantiles are over all samples of the window together. */
    private Totals totals;

    /**
     * {@code from} as ISO 8601 with {@code Z} (WIKI4AI-221) — the naive bounds are
     * UTC ({@code TIMESTAMP WITHOUT TIME ZONE}, SPEC rule 11b) and {@link Times#utc}
     * is the one place that states it.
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

    /** One actor's flow row. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class Row {

        /** Null on the unattributed row: a sample no event or comment names an actor for. */
        private Long actorId;

        /** The actor's handle, or null on the unattributed row. */
        private String actorHandle;

        /** Samples of claim→merge measured in this window. */
        private long claimToMergeSamples;

        /** Median claim→merge in seconds; null when there is no sample. */
        private Double claimToMergeMedianSeconds;

        /** p90 claim→merge in seconds (nearest-rank); null when there is no sample. */
        private Double claimToMergeP90Seconds;

        /**
         * Samples inside {@link #claimToMergeSamples} whose merged change was
         * <em>registered</em> before the window while its merge observation falls
         * inside it — the retroactive-mirror population WIKI4AI-262 flags in
         * {@code mergedMrsLateMirror}. A candidate flag, not a verdict.
         */
        private long claimToMergeLateMirrorSamples;

        /** Samples of question→answer (or question→deadline) measured in this window. */
        private long questionWaitSamples;

        /** Median question wait in seconds; null when there is no sample. */
        private Double questionWaitMedianSeconds;

        /** p90 question wait in seconds (nearest-rank); null when there is no sample. */
        private Double questionWaitP90Seconds;

        /**
         * Samples inside {@link #questionWaitSamples} that ended on the question's
         * own {@code deadline} because no decision answered it — the question
         * expired unanswered (WIKI4AI-246). The wait is real; the answer never came.
         */
        private long questionWaitExpiredSamples;

        /** Samples of review_requested→review measured in this window. */
        private long reviewWaitSamples;

        /** Median review wait in seconds; null when there is no sample. */
        private Double reviewWaitMedianSeconds;

        /** p90 review wait in seconds (nearest-rank); null when there is no sample. */
        private Double reviewWaitP90Seconds;
    }

    /** Sum of the rows; the quantiles are over ALL samples of the window together. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class Totals {

        private long actorCount;

        private long claimToMergeSamples;
        private Double claimToMergeMedianSeconds;
        private Double claimToMergeP90Seconds;
        private long claimToMergeLateMirrorSamples;

        private long questionWaitSamples;
        private Double questionWaitMedianSeconds;
        private Double questionWaitP90Seconds;
        private long questionWaitExpiredSamples;

        private long reviewWaitSamples;
        private Double reviewWaitMedianSeconds;
        private Double reviewWaitP90Seconds;
    }
}
