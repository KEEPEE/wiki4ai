package com.wiki4ai.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Data Transfer Object for Project entity.
 * Used for API request/response payloads.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ProjectDTO {

    private Long id;

    @NotBlank(message = "Project name is required")
    @Size(max = 255, message = "Project name must be at most 255 characters")
    private String name;

    @Size(max = 1000, message = "Description must be at most 1000 characters")
    private String description;

    private String slug;

    /**
     * Slug of the parent project, or null for root projects (WIKI4AI-29).
     */
    private String parentSlug;

    /**
     * Hierarchy depth: root projects have depth 1, their children depth 2, etc.
     * Maximum allowed depth is 5 (WIKI4AI-29).
     */
    private int depth;

    private int documentCount;

    /**
     * Id of the user who created this project (WIKI4AI-99). Null for legacy
     * projects created before the owner concept existed. Read-only: clients
     * cannot set it — the backend always assigns the authenticated creator.
     */
    private Long ownerId;

    /**
     * 'public' or 'private' (WIKI4AI-99). Private projects are visible only to
     * their owner and ADMIN users. Defaults to 'public' when omitted on create
     * (backward compatible).
     */
    private String visibility;

    /**
     * Whether the project is pinned to the top of the list (WIKI4AI-184). Read-only
     * here: pinning goes through POST /projects/{slug}/pin, because this DTO is also
     * a request body whose {@code name} is {@code @NotBlank}.
     */
    private boolean pinned;

    /**
     * Position inside the manual ordering (WIKI4AI-184). Read-only: assigned by the
     * reorder endpoint. Only meaningful when the list was requested with sort=manual.
     */
    private int sortOrder;

    /**
     * D-99: whether this project blocks a change whose branch is behind main. Read here;
     * written by the project update. Primitive rather than Boolean because it always has a
     * value — the column is NOT NULL with a default of false.
     */
    private boolean requireUpToDateBase;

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
