package com.wiki4ai.dto;

/**
 * WIKI4AI-231 MR2: one bound work item's wiki-vs-tracker comparison, as read
 * through {@code GET /api/v1/projects/{projectId}/external-drift}.
 *
 * <p>{@code outcome} is the {@code StatusMatch} name when the comparison ran
 * (IN_SYNC / DRIFT / UNMAPPED_WIKI_STATUS / UNKNOWN_EXTERNAL_STATUS) or an
 * explicit failure name when it could not: UNMAPPABLE_REF (the binding is not
 * addressable by this tracker), ISSUE_NOT_FOUND (the tracker has no such
 * issue), TRACKER_ERROR (the tracker did not answer usefully). Every bound
 * item produces exactly one entry — a failure is a row, never a silent skip.
 * {@code externalRaw} keeps the tracker's own status string whenever it was
 * read, and {@code detail} explains a failure in words.
 */
public record ExternalDriftEntryDTO(Long workItemId, String externalRef, String wikiStatus,
                                    String externalRaw, String outcome, String detail) {
}
