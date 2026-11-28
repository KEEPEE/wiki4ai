package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * One report from an adapter about one action it handled (WIKI4AI-251 part E) — the body
 * of {@code POST /api/v1/resources/{key}/action-results} and one element of
 * {@code GET /api/v1/resources/{key}/action-results}.
 *
 * <h2>What this response is evidence of, and what it is not</h2>
 * It is evidence of what an adapter <em>said</em>. Wiki did not watch the host, has no
 * credential for it, and cannot confirm anything beyond receiving the report. That is
 * the same boundary as the declaration on the other side of the feature: wiki publishes
 * and records, the adapter performs. A reader who wants to know whether the machine is
 * up reads the report and then the machine; the report is the wiki's honest limit.
 *
 * <h2>{@code action} speaks the card's vocabulary</h2>
 * {@code on_start} / {@code on_stop}, the words of a due-actions row — not the
 * {@code start}/{@code stop} stored in the column. A report is joined to the instruction
 * it answers by those words, so it is returned in them.
 *
 * <h2>{@code at} is the boundary; {@code createdAt} is the receipt</h2>
 * Two different instants and both matter: the boundary is what the adapter deduplicated
 * on, the receipt is when wiki took the report. A poll that ran late shows the gap
 * between them instead of hiding it.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceActionResultDTO {

    private Long id;

    private Long resourceId;

    /** The key the caller addressed — echoed so a batch response is self-describing. */
    private String resourceKey;

    /** {@code on_start} or {@code on_stop} — the edge this report answers. */
    private String action;

    /** {@code wol}, {@code command} or {@code webhook}. */
    private String kind;

    /** The boundary this report belongs to, UTC (naive field, TIMESTAMP convention). */
    private LocalDateTime at;

    /** {@code ok} | {@code failed} | {@code skipped_allowlist} | {@code skipped_duplicate}. */
    private String status;

    /** The adapter's own sentence, when it sent one. */
    private String detail;

    /** Which adapter reported, when it named itself. */
    private String adapter;

    /** When wiki accepted the report. */
    private LocalDateTime createdAt;

    /** WIKI4AI-221: {@code at} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getAtUtc() {
        return Times.utc(this.at);
    }

    /** WIKI4AI-221: {@code createdAt} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }
}
