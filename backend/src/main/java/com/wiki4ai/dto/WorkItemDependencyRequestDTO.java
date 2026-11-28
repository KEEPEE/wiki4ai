package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Request body of {@code POST /work-items/{id}/dependencies} (WIKI4AI-236).
 * A delta, not a replacement: each id adds one native dependency; existing pairs
 * are idempotent. Removing a dependency is not offered by this card — a gate
 * that only ever opens is easier to audit than one an edit can re-close.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Pridanie natívnych závislostí (dependsOn) work itemu")
public class WorkItemDependencyRequestDTO {

    @Schema(description = "ID work itemov, na ktorých tento item závisí.",
            requiredMode = Schema.RequiredMode.REQUIRED)
    private List<Long> dependsOn;
}
