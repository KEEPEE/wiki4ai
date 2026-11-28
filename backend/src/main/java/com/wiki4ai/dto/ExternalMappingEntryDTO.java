package com.wiki4ai.dto;

/**
 * WIKI4AI-231 MR2: one row of a project's external status mapping, as read
 * through {@code GET /api/v1/projects/{projectId}/external-mappings}. No time
 * fields — the mapping's freshness is not part of the comparison.
 */
public record ExternalMappingEntryDTO(String source, String wikiStatus, String externalStatus) {
}
