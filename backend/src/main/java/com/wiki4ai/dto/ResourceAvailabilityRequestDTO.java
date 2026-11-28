package com.wiki4ai.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body of {@code PUT /api/v1/resources/{key}/availability} (WIKI4AI-251 MR1).
 * <p>
 * Every field is a {@code String} on purpose. The service parses each one and answers a
 * bad value with a 400 that names the field and shows what was sent; letting Jackson
 * bind {@code LocalTime} or an enum would answer with a generic converter error and lose
 * the word the caller actually typed. The card asks for exactly that: "neznámy formát
 * days/from/to → 400 s hlasnou správou".
 *
 * <h2>The vocabulary</h2>
 * <ul>
 *   <li>{@code days} — comma-separated day names or ranges: {@code Mon-Fri},
 *       {@code Mon,Wed,Fri}, {@code Sat,Sun}. Names are the three-letter English forms
 *       (full names accepted), case-insensitive. A range is inclusive and may wrap
 *       ({@code Fri-Mon}).</li>
 *   <li>{@code from} / {@code to} — wall clock in {@code tz}, {@code HH:mm} or
 *       {@code HH:mm:ss}. {@code to} earlier than {@code from} is not an error: it is a
 *       window that crosses midnight. {@code to} equal to {@code from} is refused — it is
 *       neither.</li>
 *   <li>{@code tz} — an IANA zone id ({@code Europe/Bratislava}, {@code UTC}). Validated
 *       with {@code ZoneId.of}; an unknown id is a 400, never a silent fallback to the
 *       server's zone.</li>
 * </ul>
 *
 * <p>Request DTOs are exempt from the WIKI4AI-221 UTC-twin rule (see
 * {@code DtoTimeZoneGuardTests}): the rule is about what the server <em>sends</em>.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResourceAvailabilityRequestDTO {

    private String days;

    private String from;

    private String to;

    /** Optional; defaults to {@code UTC} so the answer never depends on the server's zone. */
    private String tz;
}
