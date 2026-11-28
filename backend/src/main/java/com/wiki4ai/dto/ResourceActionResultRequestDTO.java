package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of {@code POST /api/v1/resources/{key}/action-results}
 * (WIKI4AI-251 part E) — what an adapter says back about one action it handled.
 *
 * <h2>The card's vocabulary, not the schema's</h2>
 * {@code action} is {@code on_start} / {@code on_stop}: the same words the adapter read
 * in {@code GET /api/v1/resources/due-actions}. A reporter should not have to translate
 * an instruction into a different vocabulary to report on it, and a report that uses
 * other words than the instruction it answers is a report nobody can join to its row.
 * The database stores {@code start}/{@code stop} — the vocabulary {@code resource_actions}
 * already uses — and the translation lives in exactly one service method.
 *
 * <h2>{@code at} is the boundary, not the moment of reporting</h2>
 * The adapter deduplicates on the boundary, so the report has to carry it. The server
 * stamps its own acceptance time separately; conflating the two would make a report sent
 * late look like a boundary that happened late.
 *
 * <h2>No payload here</h2>
 * The report does not restate the MAC, the command name or the URL. Those belong to the
 * declaration; repeating them here would create a second copy that can disagree with the
 * first, and a log whose fields can contradict the row it describes is worse than a log
 * with fewer fields.
 *
 * <p>Request DTOs are exempt from the WIKI4AI-221 UTC-twin rule (see
 * {@code DtoTimeZoneGuardTests}).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceActionResultRequestDTO {

    /** Required. {@code on_start} or {@code on_stop} — the edge the report is about. */
    private String action;

    /** Required. {@code wol}, {@code command} or {@code webhook}. */
    private String kind;

    /**
     * Required. The boundary from the due-actions row, ISO 8601. A naive value is read
     * as UTC, the same rule {@code due-actions?now=} uses.
     */
    private String at;

    /**
     * Required. {@code ok}, {@code failed}, {@code skipped_allowlist} (the adapter
     * refused: the command is not in its own allowlist on that host) or
     * {@code skipped_duplicate} (this boundary was already handled).
     */
    private String status;

    /** Optional one sentence for an operator. At most 500 characters — longer is a 400. */
    private String detail;

    /** Optional id of the reporting adapter, at most 64 characters. */
    private String adapter;
}
