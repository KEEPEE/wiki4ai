package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of {@code PUT /api/v1/actors/{id}/availability} (WIKI4AI-251 MR2).
 * Same vocabulary and same parsing rules as {@code ResourceAvailabilityRequestDTO} —
 * one calculator, one grammar, so a caller who learned one has learned both.
 *
 * <p>Every field is a {@code String} on purpose: the service parses each one and answers
 * a bad value with a 400 that names the field and quotes what was sent, instead of a
 * generic converter error that loses the word the caller typed.
 *
 * <p>PUT is a whole replacement, not a patch: a schedule with a missing field is not a
 * schedule.
 *
 * <p>Request DTOs are exempt from the WIKI4AI-221 UTC-twin rule (see
 * {@code DtoTimeZoneGuardTests}).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ActorAvailabilityRequestDTO {

    private String days;

    private String from;

    private String to;

    /** Optional; defaults to {@code UTC} so the answer never depends on the server's zone. */
    private String tz;
}
