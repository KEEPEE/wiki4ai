package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * One action in the body of {@code PUT /api/v1/resources/{key}/actions}
 * (WIKI4AI-251 MR2).
 *
 * <h2>{@code kind} is required and closed; {@code payload} is checked against it</h2>
 * The kind is not free text: it selects which payload keys are mandatory, and the service
 * refuses an unknown kind with a 400 that lists the three that exist. The payload is a
 * map rather than a typed field because the three kinds have disjoint fields — binding
 * them into one DTO would mean three nullable fields whose null-ness is decided by
 * another field, which is exactly the shape that hides a caller's typo.
 *
 * <h2>What wiki does with it</h2>
 * Validates, stores, publishes. Never executes. An adapter performs the action; wiki has
 * no credentials for the hosts named here and does not acquire any.
 *
 * <p>Request DTOs are exempt from the WIKI4AI-221 UTC-twin rule (see
 * {@code DtoTimeZoneGuardTests}): that rule is about what the server <em>sends</em>.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceActionRequestDTO {

    /** Required. {@code wol}, {@code command} or {@code webhook}. */
    private String kind;

    /**
     * The kind's fields: {@code mac} for wol, {@code host} and {@code cmd} for command,
     * {@code url} for webhook. Unknown keys are refused, not ignored — a key nobody
     * reads is a typo that would otherwise sit in the row forever.
     */
    private Map<String, Object> payload;
}
