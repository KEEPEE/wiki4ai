package com.wiki4ai.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import com.wiki4ai.util.Times;
import com.fasterxml.jackson.annotation.JsonProperty;



/**
 * Data Transfer Object for a WorkItem (WIKI4AI-140). Response payload of
 * /api/v1/work-items.
 * <p>
 * Manual conversion — this project does not use MapStruct (SPEC rule 13).
 * <p>
 * The attribution and claim fields are OUTPUT ONLY. They are absent from
 * {@link WorkItemRequestDTO}, so no request body can name an actor, a lease or a
 * claim token; Jackson drops unknown properties and the values always come from
 * the verified credential and from the claim operation.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkItemDTO {

    private Long id;

    private Long projectId;

    private String title;

    private String body;

    /** 'backlog' | 'ready' | 'claimed' | 'running' | 'review' | 'done' | 'blocked' | 'cancelled'. */
    private String status;

    private String priority;

    /** Labels as a list; the DB stores them as TEXT and the service encodes them. */
    private List<String> labels;

    /**
     * WIKI4AI-220: declared touches — globs of files and {@code branch:<name>}
     * entries. The DB stores them comma-encoded like labels; an item that declared
     * nothing reads back as an empty list, exactly like labels.
     */
    private List<String> touches;

    /**
     * WIKI4AI-220: set only by the request that ran the overlap check (claim, or an
     * update that touched {@code touches} or moved the item to 'running'). Each
     * entry names the active item and the entries that matched. Absent — not an
     * empty array — when no check ran or nothing overlapped: a read of an item is
     * not a re-audit, and the field must not suggest it is.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<String> overlapWarnings;

    private Long parentId;

    private String externalRef;

    /** Actor currently holding the item, or null. */
    private Long assigneeActorId;

    /**
     * Claim token of the current lease.
     * <p>
     * <b>Never filled by the application since WIKI4AI-177.</b> This DTO answers every
     * read path of the work-items API, and a read path is answered for whoever may read
     * the project — so filling it put a 64-character lease proof into
     * {@code GET /work-items/{id}} and into one list response covering every claimed
     * item, including for a legacy web JWT. The token is returned by
     * {@link WorkItemClaimDTO} alone, from the two endpoints that issue or renew a
     * lease.
     * <p>
     * The field itself stays: callers that assemble a {@code WorkItemDTO} by hand are
     * unaffected by removing it, and {@code NON_NULL} means an unfilled field is simply
     * absent from the JSON rather than a null a client has to tolerate.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String claimToken;

    /** When the current lease expires. Omitted when there is no claim. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private LocalDateTime leaseExpiresAt;

    /** User that created the item, or null. */
    private Long createdByUserId;

    /** Actor that created the item (V19 attribution pattern). Omitted when null. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long createdByActorId;

    /** Actor that performed the last write. Omitted when null. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Long updatedByActorId;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /** Optimistic locking version; clients may rely on it to detect a concurrent write. */
    private Integer version;

    /**
     * WIKI4AI-221: ten istý okamih ako {@code leaseExpiresAt}, ale s explicitnou zónou —
     * ISO 8601 s {@code Z}. Pribúda **vedľa** naivného poľa, nie namiesto neho:
     * na tomto API beží koordinácia agentov a D-85 zakazuje meniť existujúce
     * pole. Naivné pole preto ostáva a toto je odpoveď na otázku „v akej zóne?".
     */
    @Schema(accessMode = Schema.AccessMode.READ_ONLY, description = "leaseExpiresAt ako ISO 8601 s 'Z' (UTC), WIKI4AI-221")
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public String getLeaseExpiresAtUtc() {
        return Times.utc(this.leaseExpiresAt);
    }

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
