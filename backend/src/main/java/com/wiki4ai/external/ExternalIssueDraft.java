package com.wiki4ai.external;

/**
 * WIKI4AI-237 (gap A): what a caller asks a tracker to create — the write side
 * of the 231 seam that MR3 left out. MR3 could move an issue the wiki already
 * pointed at and comment on it; nothing in the card's stack form could produce
 * that issue in the first place. This record is the argument of
 * {@link ExternalIssueAdapter#create}.
 *
 * <h2>Why the tracker's project is an argument and not a column</h2>
 * wiki4ai holds no tracker project key. {@code project_external_status_mappings}
 * (V44) maps <em>statuses</em> per (project, source) and says nothing about which
 * Jira project or GitHub repository a wiki project files into — inventing a column
 * for it would be a schema decision this card does not make. So the caller names
 * it, exactly like the caller names the {@code externalRef} when binding by hand.
 *
 * <h2>No credential, no URL</h2>
 * A draft carries no token and no base URL. The adapter is built by
 * {@code ExternalAdapterRegistry} from configuration that comes from the
 * environment; wiki4ai never learns a tracker secret from a request, and a
 * request body cannot point the adapter at a host of the caller's choosing.
 */
public record ExternalIssueDraft(ExternalSource source, String projectRef, String summary,
                                 String description, String issueType) {

    /** Jira summaries are short; the wiki title column is 255 and that is the ceiling. */
    public static final int MAX_SUMMARY_LENGTH = 255;

    public ExternalIssueDraft {
        if (source == null) {
            throw new IllegalArgumentException("an issue draft needs its tracker source");
        }
        if (projectRef == null || projectRef.isBlank()) {
            throw new IllegalArgumentException(
                    "an issue draft needs the tracker project it is filed into");
        }
        if (summary == null || summary.isBlank()) {
            throw new IllegalArgumentException("an issue draft needs a non-blank summary");
        }
        if (summary.length() > MAX_SUMMARY_LENGTH) {
            throw new IllegalArgumentException("an issue draft summary is longer than "
                    + MAX_SUMMARY_LENGTH + " characters, the work item title width");
        }
        projectRef = projectRef.trim();
        summary = summary.trim();
    }
}
