package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Body of {@code POST /projects/{projectId}/definition-of-done} (WIKI4AI-236
 * vrstva 2). One field, whole-value semantics: the POST sets the definition.
 * An empty string or null clears it — the project goes back to defining nothing,
 * which is the pre-236 behaviour for it.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Nastavenie definition of done projektu")
public class ProjectDefinitionOfDoneUpdateDTO {

    @Schema(description = "Nová definícia, napr. 'result:tested'; prázdne = vymaže definíciu",
            example = "result:tested")
    private String definitionOfDone;
}
