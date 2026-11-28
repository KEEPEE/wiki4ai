package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Request body of {@code POST /projects/{id}/actors/{actorId}/queue} (WIKI4AI-244).
 * <p>
 * The body is the whole queue, not a delta: one list is the smallest input that
 * states an order unambiguously, and a delta language ({@code move}, {@code insert
 * at}, {@code remove}) would be a second protocol to get wrong. An empty list
 * clears the queue. Every id must name a work item of this project; a foreign or
 * unknown id is a 400 naming it, never a silent drop.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Nové poradie fronty (celá fronta naraz)")
public class WorkItemQueueSetRequestDTO {

    @Schema(description = "ID work itemov v poradí, v akom ich má agent dostávať. [] frontu vyprázdni.",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private List<Long> itemIds;
}
