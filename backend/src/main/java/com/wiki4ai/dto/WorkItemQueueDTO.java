package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * The whole queue of one actor in one project (WIKI4AI-244), ordered by position.
 * Returned by {@code GET /projects/{id}/actors/{actorId}/queue} and echoed by the
 * {@code POST} that replaces the queue, so the editor sees the stored order
 * without a second read.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Fronta work itemov actora v projekte")
public class WorkItemQueueDTO {

    @Schema(description = "ID projektu")
    private Long projectId;

    @Schema(description = "ID actora, ktorého fronta to je")
    private Long actorId;

    @Schema(description = "Poradie položiek, 1-založené")
    private List<WorkItemQueueEntryDTO> entries;
}
