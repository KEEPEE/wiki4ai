package com.wiki4ai.repository;

import com.wiki4ai.model.ProjectExternalStatusMapping;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/**
 * WIKI4AI-231 MR2: reads of a project's external status mapping. Read-only in
 * this MR — writing the mapping (and any write to a tracker) is MR3's scope.
 */
public interface ProjectExternalStatusMappingRepository
        extends JpaRepository<ProjectExternalStatusMapping, Long> {

    List<ProjectExternalStatusMapping> findByProjectIdOrderBySourceAscWikiStatusAsc(Long projectId);

    List<ProjectExternalStatusMapping> findByProjectIdAndSourceOrderByWikiStatusAsc(
            Long projectId, String source);
}
