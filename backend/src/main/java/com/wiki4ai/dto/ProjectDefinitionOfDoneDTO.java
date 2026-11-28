package com.wiki4ai.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * A project's definition of done (WIKI4AI-236 vrstva 2): what a work item in this
 * project must carry before it may enter {@code done}.
 * <p>
 * {@code definitionOfDone} is the stored text (null = the project defines nothing,
 * which is every project created before this feature and every project that wants
 * the pre-236 behaviour). {@code requirements} is the same definition parsed into
 * its {@code result:<payloadKey>} parts — a convenience for UI and agents, never
 * written back. No timestamps: this DTO deliberately carries none, so the
 * {@code DtoTimeZoneGuardTests} have nothing to ask a {@code …Utc} twin about.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Schema(description = "Definition of done projektu (WIKI4AI-236)")
public class ProjectDefinitionOfDoneDTO {

    @Schema(description = "ID projektu")
    private Long projectId;

    @Schema(description = "Definícia ako uložený text, napr. 'result:tested'; null = projekt nedefinuje")
    private String definitionOfDone;

    @Schema(description = "Definícia rozložená na požiadavky shape 'result:<payloadKey>'")
    private List<String> requirements;
}
