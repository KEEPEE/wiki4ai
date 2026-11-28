package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of {@code POST /api/v1/actors/{id}/override} (WIKI4AI-251 MR2).
 * Same grammar as {@code ResourceOverrideRequestDTO}: the window's end is required and
 * may be spelled {@code to} or {@code until}; {@code from} defaults to now;
 * {@code mode} is the direction and has no default.
 *
 * <h2>What an actor override is for</h2>
 * The recurring window says "this agent works Mon-Fri 08:00-16:00". The override says
 * "not this Tuesday" ({@code off}) or "yes, this Saturday" ({@code on}). Both feed the
 * claim gate and the {@code window_closing} inbox item, which read the <em>effective</em>
 * window — an override that ends an availability early is the common case, and it is the
 * one a recurring schedule cannot express.
 *
 * <p>Request DTOs are exempt from the WIKI4AI-221 UTC-twin rule (see
 * {@code DtoTimeZoneGuardTests}).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorOverrideRequestDTO {

    private String from;

    private String to;

    /** Alias of {@code to}. Both present with different values → 400. */
    private String until;

    /** Required. {@code on} (available for the window) or {@code off} (not available). */
    private String mode;

    /** Free-text reason, carried into every read of the override. */
    private String note;
}
