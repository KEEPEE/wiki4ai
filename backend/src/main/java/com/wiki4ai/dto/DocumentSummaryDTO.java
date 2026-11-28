package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Lightweight Data Transfer Object for Document listing operations.
 * Same as {@link DocumentDTO} but excludes the 'content' field to keep
 * paginated list responses small and efficient.
 * Used by GET /documents (paginated list) endpoint.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DocumentSummaryDTO {

    private Long id;

    private String title;

    private String slug;

    private Long projectId;

    /**
     * Id of the user who created this document (WIKI4AI-99). Null for legacy
     * documents. Read-only — assigned by the backend on create.
     */
    private Long ownerId;

    /**
     * 'public' or 'private' (WIKI4AI-99). Private documents are listed only for
     * their owner and ADMIN users.
     */
    private String visibility;

    /**
     * Whether the document is pinned to the top of its project's list (WIKI4AI-184).
     * Read-only: pinning goes through POST .../documents/{docSlug}/pin.
     */
    private boolean pinned;

    /**
     * Position inside the manual ordering of its project (WIKI4AI-184). Read-only:
     * assigned by the reorder endpoint. Only meaningful with sort=manual.
     */
    private int sortOrder;

    private List<Long> linkedDocuments;

    private java.time.LocalDateTime createdAt;

    private java.time.LocalDateTime updatedAt;

    /**
     * WIKI4AI-221: ten istý okamih ako {@code createdAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getCreatedAtUtc() {
        return Times.utc(this.createdAt);
    }

    /**
     * WIKI4AI-221: ten istý okamih ako {@code updatedAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getUpdatedAtUtc() {
        return Times.utc(this.updatedAt);
    }

}
