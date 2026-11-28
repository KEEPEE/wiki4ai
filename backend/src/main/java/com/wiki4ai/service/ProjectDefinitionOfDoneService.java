package com.wiki4ai.service;

import com.wiki4ai.dto.ProjectDefinitionOfDoneDTO;
import com.wiki4ai.dto.ProjectDefinitionOfDoneUpdateDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Project;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.util.DefinitionOfDoneGrammar;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Read and write of a project's definition of done (WIKI4AI-236 vrstva 2).
 * <p>
 * The shape copies {@code ProjectEscalationPolicyService}, the closest neighbour:
 * reading is open to anyone who can see the project (someone else's private
 * project is a 404, never a 403 that would reveal existence); writing is the
 * project's admin — owner, ADMIN user, or an actor whose role reaches the admin
 * ceiling. A definition is a governance rule over every actor in the project,
 * including workers, so it is not a worker's to set.
 * <p>
 * The grammar is validated here, at the write door: a stored definition always
 * parses, which is what lets {@code WorkItemService} treat an unparsable row as
 * "no definition" instead of refusing every {@code done} in that project.
 * Enforcement of the definition itself is in {@code WorkItemService}, not here —
 * the same reason the 150 invariant lives there: the one edge that can reach
 * {@code done} is the one place the rule belongs.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ProjectDefinitionOfDoneService {

    private final ProjectRepository projectRepository;
    private final ProjectActorService projectActorService;

    /** The definition as the project sees it. Invisible or unknown project → 404. */
    public ProjectDefinitionOfDoneDTO getDefinition(Long projectId, String username) {
        Project project = projectActorService.requireVisibleProject(projectId, username);
        return toDTO(project);
    }

    /**
     * Set (or clear) the definition. Requires the project's admin. The value is
     * parsed before it is stored; an unparsable requirement is a 400 — the request
     * text is the problem, exactly like every other 400 in this API. An empty or
     * null value clears the definition: the project behaves as before 236.
     */
    @Transactional
    public ProjectDefinitionOfDoneDTO setDefinition(Long projectId,
                                                    ProjectDefinitionOfDoneUpdateDTO dto,
                                                    String username) {
        Project project = projectActorService.requireVisibleProjectForAdmin(
                projectId, username, "set the definition of done of");
        String raw = dto == null ? null : dto.getDefinitionOfDone();
        List<String> requirements;
        try {
            requirements = DefinitionOfDoneGrammar.parse(raw);
        } catch (IllegalArgumentException badGrammar) {
            throw new BadRequestException(badGrammar.getMessage());
        }
        // Whole-value write: empty parse = no definition = null, so the stored row
        // and the runtime check agree on what "the project defines nothing" means.
        project.setDefinitionOfDone(requirements.isEmpty()
                ? null
                : String.join(",", requirements));
        projectRepository.save(project);
        return toDTO(project);
    }

    private ProjectDefinitionOfDoneDTO toDTO(Project project) {
        List<String> requirements;
        try {
            requirements = DefinitionOfDoneGrammar.parse(project.getDefinitionOfDone());
        } catch (IllegalArgumentException unparsableRow) {
            // Defensive: the write door validates, so this is a hand-written row.
            // Report it as no definition rather than failing the read.
            requirements = List.of();
        }
        return ProjectDefinitionOfDoneDTO.builder()
                .projectId(project.getId())
                .definitionOfDone(project.getDefinitionOfDone())
                .requirements(requirements)
                .build();
    }
}
