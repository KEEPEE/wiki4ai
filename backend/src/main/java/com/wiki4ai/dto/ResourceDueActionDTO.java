package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.wiki4ai.util.Times;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * One action an adapter has to run right now (WIKI4AI-251 MR2) — one element of
 * {@code GET /api/v1/resources/due-actions}.
 *
 * <h2>Why the boundary is in the row at all</h2>
 * The adapter polls. A row that only said "run this" would leave the adapter guessing
 * which edge it is reacting to and when that edge actually is — and a poll that lands
 * twice inside the window, or once late, has to be able to tell. {@code at} is the
 * boundary itself, computed from the resource's schedule with its overrides applied, so
 * the adapter can log, deduplicate and reconcile against a real instant instead of
 * against the time it happened to wake up.
 *
 * <h2>{@code action} is the card's vocabulary, not a JSON key</h2>
 * {@code on_start} — the window opens at {@code at}, bring the resource up.
 * {@code on_stop} — the window closes at {@code at}, take it down. The keys of this
 * object stay camelCase like the rest of this API; the snake_case pair lives here, in
 * the value, which is where the card put it.
 *
 * <h2>{@code source} says which rule made this boundary</h2>
 * {@code schedule} for the recurring window, {@code override} for a temporary exception.
 * A close caused by an override is a maintenance shutdown, not the end of a shift, and
 * an adapter that treats them the same will take a machine down for a holiday and leave
 * it down. {@code note} carries the override's reason when it has one.
 *
 * <h2>Wiki does not run this</h2>
 * There is no status field, because wiki has no knowledge of whether the adapter did
 * anything. The row is an instruction derived from a plan, and it stays that way.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceDueActionDTO {

    private String resourceKey;

    /** {@code on_start} (window opens at {@code at}) or {@code on_stop} (it closes). */
    private String action;

    /** {@code wol}, {@code command} or {@code webhook}. */
    private String kind;

    /** The declared payload, as declared. */
    private Map<String, Object> payload;

    /** The boundary this action belongs to, UTC (naive field, TIMESTAMP convention). */
    private LocalDateTime at;

    /** {@code schedule} or {@code override} — which rule produced this boundary. */
    private String source;

    /** The override's note when {@code source} is {@code override}, else null. */
    private String note;

    /** WIKI4AI-221: {@code at} with an explicit zone. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getAtUtc() {
        return Times.utc(this.at);
    }
}
