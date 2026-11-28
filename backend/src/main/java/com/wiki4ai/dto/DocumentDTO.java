package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Data Transfer Object for Document entity.
 * Used for API request/response payloads.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DocumentDTO {

    private Long id;

    @NotBlank(message = "Document title is required")
    private String title;

    private String slug;

    private String content;

    private Long projectId;

    /**
     * Id of the user who created this document (WIKI4AI-99). Null for legacy
     * documents created before the owner concept existed. Read-only: clients
     * cannot set it — the backend always assigns the authenticated creator.
     */
    private Long ownerId;

    /**
     * 'public' or 'private' (WIKI4AI-99). A private document is visible only to
     * its owner and ADMIN users, even inside a public project. Defaults to
     * 'public' when omitted on create (backward compatible).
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
     * WIKI4AI-72: optimistic locking version. Clients read this and may send it
     * back as expectedVersion on update to detect concurrent modifications
     * (stale value -> 409 Conflict). Always present: existing rows were
     * backfilled to 0 by migration V11, new documents start at 0.
     */
    private Long version;

    @Schema(description = "Number of contentEdits applied in this update. "
            + "Only non-null when the update used contentEdits; null on reads and full-replace updates.")
    private Integer editsApplied;

    /**
     * WIKI4AI-134: id of the actor (agent / human / service) that created this
     * document, or null when the creating caller carried no actor. Read-only —
     * the backend takes it from the verified credential, never from the client.
     * Omitted from the JSON when null, so existing responses are unchanged.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "WIKI4AI-134: actor that created the document. Null/omitted when the "
            + "caller carried no actor. Read-only: a value sent by the client is ignored.")
    private Long createdByActorId;

    /**
     * WIKI4AI-134: id of the actor that performed the last update, or null.
     * Read-only for the same reason as {@code createdByActorId}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "WIKI4AI-134: actor that last updated the document. Null/omitted when "
            + "the caller carried no actor. Read-only: a value sent by the client is ignored.")
    private Long updatedByActorId;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "Relevance score from hybrid search (Reciprocal Rank Fusion over text + vector "
            + "rankings; higher is better). Only present on /search results; omitted otherwise.")
    private Double score;

    /**
     * WIKI4AI-221: ten istý okamih ako {@code createdAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "createdAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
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
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "updatedAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getUpdatedAtUtc() {
        return Times.utc(this.updatedAt);
    }

}
