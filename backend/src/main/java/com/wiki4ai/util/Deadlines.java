package com.wiki4ai.util;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

/**
 * Reading the deadline of a question (WIKI4AI-246).
 *
 * <p>One parser on purpose. The list of open questions both <em>sorts</em> by the deadline
 * and says whether it has <em>already passed</em>. If those two asked the clock on their
 * own, one row could sort as future and expire in the same response — which is exactly the
 * contradiction an agent would have to notice by hand. So the sort key and the expiry
 * check call this one method.
 *
 * <p>The accepted shapes are the three the comment contract accepts for a {@code question}
 * payload: a plain date, an offset date-time, an instant. Anything else is not a deadline
 * and returns null rather than a guess — a question whose deadline cannot be read is a
 * question that cannot expire, and inventing an expiry for it would let an agent act on a
 * fallback nobody agreed to.
 *
 * <p>A plain date means the <strong>end</strong> of that day in UTC, not its start. A
 * question due "Friday" is still open on Friday afternoon; treating midnight as the
 * deadline would silently shorten every date-only question by a day.
 */
public final class Deadlines {

    private Deadlines() {
    }

    /**
     * The instant at which this deadline bites, or {@code null} when the string is not a
     * readable deadline (including {@code null} and blank).
     */
    public static Instant parse(String deadline) {
        if (deadline == null || deadline.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(deadline)
                    .atTime(23, 59, 59)
                    .toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            // not a plain date
        }
        try {
            return OffsetDateTime.parse(deadline).toInstant();
        } catch (DateTimeParseException ignored) {
            // not an offset date-time
        }
        try {
            return Instant.parse(deadline);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }
}
