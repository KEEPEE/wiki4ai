package com.wiki4ai.dto;

import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request payload of {@code POST /api/v1/work-items/{id}/cancel} (WIKI4AI-237).
 * <p>
 * The card's three choices for the items that wait for the cancelled one:
 * <ul>
 *   <li>{@code keep} (default) — the dependency edges are removed, the dependents
 *       run free ("zrušiť závislosť");</li>
 *   <li>{@code cancel} — the dependents are cancelled with the same reason
 *       ("vyradiť aj závislé úlohy");</li>
 *   <li>{@code redirect} — every edge onto the cancelled item is re-pointed at
 *       {@code redirectTo} ("presmerovať závislosť na inú úlohu").</li>
 * </ul>
 * The reason is required here and optional on a plain status change: a cancelled
 * item without a stated reason leaves the board with a hole nobody can explain,
 * and the card makes the reason mandatory ("cancelled s povinným dôvodom").
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class WorkItemCancelRequestDTO {

    @Size(max = 4000, message = "Cancel reason must be at most 4000 characters")
    private String reason;

    /** 'keep' | 'cancel' | 'redirect'; null means 'keep'. */
    @Size(max = 16, message = "dependents must be at most 16 characters")
    private String dependents;

    /** Required when {@code dependents='redirect'}: the new dependency target. */
    private Long redirectTo;
}
