package com.wiki4ai.dto;

import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request payload of {@code POST /api/v1/work-items/{id}/external/create}
 * (WIKI4AI-237 gap A — „voliteľne s vytvorením Jira úlohy cez adaptér 231").
 *
 * <p><b>What the caller names.</b> Which tracker to file into ({@code source})
 * and which tracker project ({@code projectRef}: a Jira project key like
 * {@code SMOKE}, a GitHub repository like {@code acme/board}). The summary and
 * the description are NOT fields of this request: they are the work item's own
 * title and body, so the tracker issue and the stack item cannot disagree about
 * what the work is.
 *
 * <p><b>What the caller cannot name.</b> No token, no base URL, no tracker
 * account. The adapter is built by {@code ExternalAdapterRegistry} from
 * configuration that comes from the environment; a request body can never point
 * wiki4ai at a host of the caller's choosing, and no credential travels through
 * this DTO in either direction.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ExternalIssueCreateRequestDTO {

    /** 'jira' | 'github' — which adapter speaks this tracker. Required. */
    @Size(max = 16, message = "source must be at most 16 characters")
    private String source;

    /**
     * The tracker project the issue is filed into: a Jira project key
     * ({@code SMOKE}) or a GitHub repository ({@code owner/repo}). Required.
     */
    @Size(max = 128, message = "projectRef must be at most 128 characters")
    private String projectRef;

    /**
     * Jira only: the issue type name. Optional; the adapter's default
     * ({@code Task}) is used when absent, and a tracker that has no such type
     * answers with its own refusal rather than a substituted type.
     */
    @Size(max = 64, message = "issueType must be at most 64 characters")
    private String issueType;
}
