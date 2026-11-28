package com.wiki4ai.service;

import com.wiki4ai.dto.ExternalDriftEntryDTO;
import com.wiki4ai.dto.ExternalMappingEntryDTO;
import com.wiki4ai.exception.ExternalAdapterException;
import com.wiki4ai.exception.ExternalIssueNotFoundException;
import com.wiki4ai.exception.UnmappableExternalRefException;
import com.wiki4ai.external.ExternalIssueAdapter;
import com.wiki4ai.external.ExternalIssueSnapshot;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.live.ExternalAdapterRegistry;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectExternalStatusMapping;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.repository.ProjectExternalStatusMappingRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemRepository;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * WIKI4AI-231 MR2: the read surface — mapping and drift only; writing to a
 * tracker is MR 3. Every bound work item yields exactly one drift entry:
 * unaddressable ref, missing issue and tracker failure are named rows, never
 * silent skips. Items with no externalRef are unbound — nothing to compare.
 */
@Service
public class ExternalSyncQueryService {

    private final WorkItemRepository workItemRepository;
    private final ProjectExternalStatusMappingRepository mappingRepository;
    private final ExternalAdapterRegistry adapters;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;

    /**
     * WIKI4AI-141: the ADMIN half of {@link #requireVisibleProject} — an agent token of
     * an ADMIN owner without the admin scope no longer sees foreign private projects.
     */
    private final EffectiveAdmin effectiveAdmin;

    public ExternalSyncQueryService(WorkItemRepository workItemRepository,
                                    ProjectExternalStatusMappingRepository mappingRepository,
                                    ExternalAdapterRegistry adapters,
                                    ProjectRepository projectRepository,
                                    UserRepository userRepository,
                                    EffectiveAdmin effectiveAdmin) {
        this.workItemRepository = workItemRepository;
        this.mappingRepository = mappingRepository;
        this.adapters = adapters;
        this.projectRepository = projectRepository;
        this.userRepository = userRepository;
        this.effectiveAdmin = effectiveAdmin;
    }

    /** The project's mapping rows; {@code sourceKey} null or blank means all sources. */
    public List<ExternalMappingEntryDTO> mappings(Long projectId, String sourceKey,
                                                  String username) {
        requireVisibleProject(projectId, resolveUser(username));
        List<ProjectExternalStatusMapping> rows;
        if (sourceKey == null || sourceKey.isBlank()) {
            rows = mappingRepository.findByProjectIdOrderBySourceAscWikiStatusAsc(projectId);
        } else {
            rows = mappingRepository.findByProjectIdAndSourceOrderByWikiStatusAsc(
                    projectId, requireSource(sourceKey).key());
        }
        return rows.stream()
                .map(row -> new ExternalMappingEntryDTO(
                        row.getSource(), row.getWikiStatus(), row.getExternalStatus()))
                .toList();
    }

    /** Wiki-vs-tracker comparison for every work item bound to {@code sourceKey}. */
    public List<ExternalDriftEntryDTO> drift(Long projectId, String sourceKey, String username) {
        requireVisibleProject(projectId, resolveUser(username));
        ExternalSource source = requireSource(sourceKey);
        ExternalIssueAdapter adapter = adapters.adapterFor(source, projectId);
        List<ExternalDriftEntryDTO> entries = new ArrayList<>();
        for (WorkItem item : workItemRepository.findByProjectIdOrderByCreatedAtDesc(projectId)) {
            String ref = item.getExternalRef();
            if (ref == null || ref.isBlank()) {
                continue;
            }
            try {
                ExternalIssueSnapshot snapshot = adapter.find(adapter.parseRef(ref));
                var comparison = adapter.compareStatus(item.getStatus(), snapshot.status());
                entries.add(new ExternalDriftEntryDTO(item.getId(), ref, item.getStatus(),
                        comparison.externalRaw(), comparison.match().name(), null));
            } catch (ExternalAdapterException e) {
                entries.add(new ExternalDriftEntryDTO(item.getId(), ref, item.getStatus(),
                        null, explicitOutcome(e), e.getMessage()));
            }
        }
        return entries;
    }

    private static ExternalSource requireSource(String sourceKey) {
        ExternalSource source = ExternalSource.fromKey(sourceKey);
        if (source == null) {
            throw new ExternalAdapterException("unknown external source '" + sourceKey
                    + "' — known sources: jira, github");
        }
        return source;
    }

    /** The failure family named, not swallowed — the row says what went wrong. */
    private static String explicitOutcome(ExternalAdapterException e) {
        if (e instanceof UnmappableExternalRefException) {
            return "UNMAPPABLE_REF";
        }
        if (e instanceof ExternalIssueNotFoundException) {
            return "ISSUE_NOT_FOUND";
        }
        return "TRACKER_ERROR";
    }

    // Visibility: same rule as WorkItemService — a foreign private project is 404,
    // so neither the mapping rows nor a tracker round-trip leak through them.
    private void requireVisibleProject(Long projectId, User user) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new EntityNotFoundException("Project not found with id: " + projectId));
        if (Project.VISIBILITY_PRIVATE.equals(project.getVisibility())) {
            boolean owner = user != null && project.getOwner() != null
                    && user.getId() != null && user.getId().equals(project.getOwner().getId());
            if (!(owner || effectiveAdmin.mayActAsAdmin(user))) {
                throw new EntityNotFoundException("Project not found with id: " + projectId);
            }
        }
    }

    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }
}
