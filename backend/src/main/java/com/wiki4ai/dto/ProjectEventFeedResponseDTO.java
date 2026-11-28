package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Data Transfer Object of {@code GET /api/v1/projects/{id}/events} (WIKI4AI-222).
 *
 * <h2>Same envelope convention as the actor inbox (WIKI4AI-152)</h2>
 * One opaque {@code nextCursor} carrying one keyset position per stream, items
 * chronological by {@code created_at} with id as tie-break, and a limit that is
 * per stream. A single number cannot advance two independent id sequences
 * ({@code work_item_events.id} and {@code work_item_comments.id}) without
 * skipping or repeating rows — the reasoning that made the inbox cursor
 * per-stream is unchanged here, and the card asks for the same convention.
 *
 * <h2>GET never advances anything</h2>
 * The feed has no marker and no side effect: the cursor is the caller's private
 * position, returned to it verbatim. Two calls with an unchanged cursor and no
 * new rows return an empty {@code items} (the AC of WIKI4AI-222).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
@Schema(description = "Projektovy feed udalosti: dva prudy, jeden kurzor (WIKI4AI-222)")
public class ProjectEventFeedResponseDTO {

    @Schema(description = "Udalosti, chronologicky podla created_at, s id ako tie-break")
    private List<ProjectEventDTO> items;

    @Schema(description = "Nepriehladny kurzor pre dalsie volanie. Vrat ho presne tak, ako prisiel.")
    private String nextCursor;

    @Schema(description = "Limit, ktory sa skutocne pouzil (default 50, strop 50)", example = "50")
    private int limit;

    @Schema(description = "Pocet poloziek v tejto odpovedi (sucet cez dva prudy)")
    private int totalElements;
}
