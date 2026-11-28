package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of {@code PUT /api/v1/resources/{key}/actions} (WIKI4AI-251 MR2).
 *
 * <h2>PUT replaces both edges, and {@code null} means "no action there"</h2>
 * This is a whole replacement, not a patch: the body states both edges of the window and
 * whatever it does not state is removed. A direction that is {@code null} (or absent)
 * deletes that edge's row. That is the only reading that makes the call idempotent — a
 * patch would leave an old {@code on_stop} behind after its owner meant to drop it, and
 * the adapter would keep acting on an instruction nobody declared.
 *
 * <h2>Why the slots are camelCase and their values are not</h2>
 * The JSON keys follow the house style of this API ({@code onStart}, {@code onStop}, like
 * {@code resourceKey} and {@code fromAt} everywhere else). The card's vocabulary
 * {@code on_start} / {@code on_stop} is kept where the card puts it: as the
 * {@code action} <em>value</em> of a due-actions row. One vocabulary, one place.
 *
 * <p>Request DTOs are exempt from the WIKI4AI-221 UTC-twin rule (see
 * {@code DtoTimeZoneGuardTests}).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceActionsRequestDTO {

    /** Action to run when the window opens; null removes it. */
    private ResourceActionRequestDTO onStart;

    /** Action to run when the window closes; null removes it. */
    private ResourceActionRequestDTO onStop;
}
