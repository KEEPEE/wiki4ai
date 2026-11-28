package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of {@code POST /api/v1/resources/{key}/override} (WIKI4AI-251 MR1).
 *
 * <h2>{@code to} or {@code until}, and what {@code from} may be left out of</h2>
 * The window's end is required and may be spelled either way — {@code to} or
 * {@code until} are the same field, and the card's example ("dnes do 23:00") is the
 * spelling a human types. Giving both with different values is a 400, not a precedence:
 * two different answers to one question is a caller error. {@code from} is optional and
 * defaults to now, which is what "starting now" means.
 *
 * <h2>How a time is read</h2>
 * <ul>
 *   <li>{@code 2026-11-25T23:00:00Z} or {@code 2026-11-25T23:00:00+01:00} — an instant,
 *       converted to UTC. Unambiguous, and what a machine should send.</li>
 *   <li>{@code 2026-11-25T23:00:00} — no zone given, so it is read as wall clock in the
 *       resource's availability zone ({@code tz}), falling back to UTC when the resource
 *       has no schedule. That is what "dnes do 23:00" means to the person typing it; the
 *       400 message and the tool docstring both say so, so it is never a silent guess.</li>
 * </ul>
 * Anything else — a bare date, {@code "23:00"}, {@code "tomorrow"} — is a 400 naming the
 * field and the value.
 *
 * <h2>{@code mode} — the direction, and it is required</h2>
 * {@code on} makes the resource available for the span; {@code off} makes it unavailable.
 * A widened window without the second option could not say "off for maintenance", which
 * is the other half of an exception — so the direction is the one field a caller has to
 * state, and there is no default for it. A missing {@code mode} and an unknown one are
 * both a 400 that names the field and lists the two values that exist.
 *
 * <p>The field this replaced was called {@code state} and carried {@code open} or
 * {@code closed}. That name described the row, not the direction, and the response of the
 * same resource now spells the direction {@code mode} and the row's activity
 * {@code status}. One word per fact, on the way in and on the way out.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceOverrideRequestDTO {

    private String from;

    private String to;

    /** Alias of {@code to}. Both present with different values → 400. */
    private String until;

    /** Required. {@code on} (available for the window) or {@code off} (not available). */
    private String mode;

    /** Free-text reason, carried into every read of the override. */
    private String note;
}
