package com.wiki4ai.dto;

import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Request payload of /api/v1/work-items — POST (create) and PUT (update)
 * (WIKI4AI-140).
 * <p>
 * One class for both verbs on purpose: PUT has PATCH semantics (a null field
 * means "do not change it"), so a separate update DTO would only duplicate the
 * same fields. Required-ness is decided in {@code WorkItemService}, not by bean
 * validation, because what is required depends on the verb.
 * <p>
 * <b>What is deliberately NOT here.</b> There is no {@code createdByActorId},
 * {@code updatedByActorId}, {@code assigneeActorId}, {@code claimToken},
 * {@code leaseExpiresAt} or {@code version} field. Attribution comes from the
 * verified credential ({@code RequestActorResolver}), the claim triple is written
 * by the claim operation, and the version is managed by JPA. A client cannot
 * name an actor, forge a lease or pick a version — see
 * {@code WorkItemServiceTest}, which asserts this shape.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkItemRequestDTO {

    /** Target project. Required on POST; ignored on PUT (an item does not move projects). */
    private Long projectId;

    @Size(max = 255, message = "Work item title must be at most 255 characters")
    private String title;

    private String body;

    /**
     * Requested state. On POST it may be any state except 'claimed'
     * (default 'backlog'). On PUT it must be a legal transition from the current
     * state, and 'claimed' is never accepted — it is reachable only through
     * POST /api/v1/work-items/{id}/claim.
     */
    @Size(max = 16, message = "Status must be at most 16 characters")
    private String status;

    /**
     * WIKI4AI-216: why this request is being made. It is not a column of the work item
     * and it is not stored on it — its only home is the automatic {@code status} comment
     * that a state change now leaves behind, which is what makes a state change
     * attributable when nobody thought to write a comment about it.
     * <p>
     * Absent or blank is written as "bez dôvodu". The API neither refuses a change for
     * having no reason (the transition rules already refused what they meant to refuse)
     * nor invents a sentence nobody said.
     */
    @Size(max = 500, message = "Reason must be at most 500 characters")
    private String reason;

    @Size(max = 16, message = "Priority must be at most 16 characters")
    private String priority;

    /**
     * Labels. On PUT, null means "keep the current labels" and an empty list
     * means "remove all labels".
     */
    private List<String> labels;

    /**
     * WIKI4AI-220: declared touches — file globs ({@code backend/src/**},
     * {@code *.rs}) and {@code branch:<name>} entries. Same PATCH semantics as
     * labels: null keeps, empty list clears. The service validates each entry
     * (length, count) and the overlap check runs on claim and on an update that
     * changes them.
     */
    private List<String> touches;

    private Long parentId;

    @Size(max = 128, message = "External reference must be at most 128 characters")
    private String externalRef;

    /**
     * WIKI4AI-237 follow-up: the additive unbind signal, PUT only. The existing
     * semantics of {@code externalRef} stay exactly as they were — null (absent)
     * means "keep the current binding", a blank string stays a 400 — so a client
     * that never sends this field cannot observe any difference (D-85).
     * <p>
     * {@code true} releases the binding: the item's {@code externalRef} becomes
     * null, the item leaves the drift surface and the sync loop stops writing to
     * the tracker for it. Releasing never writes to the tracker — unbinding is a
     * wiki4ai-side decision about a local column, not an instruction to the
     * tracker. Combining {@code clearExternalRef=true} with a non-null
     * {@code externalRef} in one request is a 400: one request cannot name two
     * different futures for one column. On POST there is nothing to unbind, so
     * {@code true} there is refused the same way.
     */
    private Boolean clearExternalRef;
}
