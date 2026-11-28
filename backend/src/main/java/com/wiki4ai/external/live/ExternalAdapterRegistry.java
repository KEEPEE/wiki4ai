package com.wiki4ai.external.live;

import com.wiki4ai.exception.ExternalAdapterException;
import com.wiki4ai.external.ExternalIssueAdapter;
import com.wiki4ai.external.ExternalSource;
import com.wiki4ai.external.ExternalStatusMapping;
import com.wiki4ai.model.ProjectExternalStatusMapping;
import com.wiki4ai.repository.ProjectExternalStatusMappingRepository;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WIKI4AI-231 MR2: one adapter per (source, project) — carrying the project's
 * mapping is what makes the mapping per-project. An unconfigured tracker is an
 * explicit {@link ExternalAdapterException} naming the property to set. The
 * Authorization value is assembled from configuration and never logged.
 */
@Service
public class ExternalAdapterRegistry {

    private final ExternalHttpTransport transport;
    private final ExternalAdapterProperties properties;
    private final ProjectExternalStatusMappingRepository mappingRepository;

    public ExternalAdapterRegistry(ExternalHttpTransport transport,
                                   ExternalAdapterProperties properties,
                                   ProjectExternalStatusMappingRepository mappingRepository) {
        this.transport = transport;
        this.properties = properties;
        this.mappingRepository = mappingRepository;
    }

    public boolean isConfigured(ExternalSource source) {
        return properties.isConfigured(source);
    }

    public ExternalIssueAdapter adapterFor(ExternalSource source, Long projectId) {
        if (!properties.isConfigured(source)) {
            throw new ExternalAdapterException("no " + source.key()
                    + " adapter is configured — set wiki4ai.external." + source.key()
                    + ".base-url and its token property (from the environment)");
        }
        return build(source, properties.baseUrl(source), authorization(source),
                mappingFor(source, projectId));
    }

    /** The project's mapping rows for one source, as the MR 1 model. */
    public ExternalStatusMapping mappingFor(ExternalSource source, Long projectId) {
        Map<String, String> pairs = new LinkedHashMap<>();
        for (ProjectExternalStatusMapping row
                : mappingRepository.findByProjectIdAndSourceOrderByWikiStatusAsc(
                        projectId, source.key())) {
            pairs.put(row.getWikiStatus(), row.getExternalStatus());
        }
        return ExternalStatusMapping.of(pairs);
    }

    private ExternalIssueAdapter build(ExternalSource source, String baseUrl,
                                       String authorization, ExternalStatusMapping mapping) {
        return switch (source) {
            case JIRA -> new JiraIssueAdapter(transport, baseUrl, authorization, mapping);
            case GITHUB -> new GithubIssueAdapter(transport, baseUrl, authorization, mapping);
        };
    }

    /** Jira Cloud: Basic from email+token when an email is set, else Bearer PAT. */
    private String authorization(ExternalSource source) {
        if (source == ExternalSource.JIRA) {
            String email = properties.jiraEmail();
            if (email != null && !email.isBlank()) {
                String pair = email + ":" + properties.jiraToken();
                return "Basic " + Base64.getEncoder()
                        .encodeToString(pair.getBytes(StandardCharsets.UTF_8));
            }
            return "Bearer " + properties.jiraToken();
        }
        return "Bearer " + properties.githubToken();
    }
}
