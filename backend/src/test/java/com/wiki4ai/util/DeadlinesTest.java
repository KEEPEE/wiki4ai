package com.wiki4ai.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-246: the deadline of a question is read by two callers at once — the sort of the
 * open-questions list and the "already passed" flag on the row. Both go through this one
 * parser, so these tests are the contract of both.
 */
class DeadlinesTest {

    @Test
    @DisplayName("a plain date means the end of that day in UTC, not its start")
    void plainDateIsEndOfDay() {
        assertThat(Deadlines.parse("2026-11-25"))
                .isEqualTo(Instant.parse("2026-11-25T23:59:59Z"));
        // Friday afternoon is still before a Friday deadline — the whole point of the rule.
        assertThat(Deadlines.parse("2026-11-25")).isAfter(Instant.parse("2026-11-25T12:00:00Z"));
    }

    @Test
    @DisplayName("an offset date-time keeps its own offset")
    void offsetDateTimeKeepsItsOffset() {
        assertThat(Deadlines.parse("2026-11-25T10:00:00+01:00"))
                .isEqualTo(Instant.parse("2026-11-25T09:00:00Z"));
    }

    @Test
    @DisplayName("an instant is the instant")
    void instantIsInstant() {
        assertThat(Deadlines.parse("2026-11-25T07:30:00Z"))
                .isEqualTo(Instant.parse("2026-11-25T07:30:00Z"));
    }

    @Test
    @DisplayName("what is not a deadline returns null instead of a guess")
    void unreadableDeadlineIsNull() {
        assertThat(Deadlines.parse(null)).isNull();
        assertThat(Deadlines.parse("   ")).isNull();
        assertThat(Deadlines.parse("Friday")).isNull();
        assertThat(Deadlines.parse("25.11.2026")).isNull();
        assertThat(Deadlines.parse("2026-13-01")).isNull();
    }
}
