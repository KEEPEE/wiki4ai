package com.wiki4ai.service;

import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.service.ResourceScheduleCalculator.Evaluation;
import com.wiki4ai.service.ResourceScheduleCalculator.Interval;
import com.wiki4ai.service.ResourceScheduleCalculator.Transition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The four behaviours WIKI4AI-251 asks to be proven, proven without a database.
 *
 * <p>{@link ResourceScheduleCalculator} is pure, so these are unit tests: no Spring
 * context, no H2, no fixtures. Every case states its inputs as a human would state a
 * schedule ("Mon-Fri, 07:00 to 21:30, Bratislava time") and asserts the answer at a
 * named instant.
 *
 * <h2>What is pinned here</h2>
 * <ul>
 *   <li>a Mon-Fri week: the weekend is a gap, and the next opening is Monday, not
 *       Saturday;</li>
 *   <li>a window that crosses midnight: 22:00-06:00 on Monday is still open at 05:00
 *       Tuesday, and the flip belongs to Tuesday;</li>
 *   <li>an override that changes the window — widened and blocked, both;</li>
 *   <li>the state dictionary of the card — {@code available}, {@code scheduled_off},
 *     {@code override_on}, {@code override_off} — pinned as words, and {@code scheduled_off}
 *     kept distinct from {@code offline}: the calculator has no word for offline and
 *     produces no such value;</li>
 *   <li>DST: two windows that both read "01:30 to 03:30" are one real hour apart on the
 *       day the clocks jump and two the day before. A fixed Duration would get both
 *       days wrong in opposite directions.</li>
 * </ul>
 */
@DisplayName("ResourceScheduleCalculator: schedule arithmetic")
class ResourceScheduleCalculatorTest {

    private static final ZoneId BRATISLAVA = ZoneId.of("Europe/Bratislava");

    private static final String MON_FRI = "Mon-Fri";

    private static final LocalTime SEVEN = LocalTime.of(7, 0);

    private static final LocalTime TWENTY_ONE_THIRTY = LocalTime.of(21, 30);

    private static ZonedDateTime at(String date, String time) {
        return ZonedDateTime.of(LocalDate.parse(date), LocalTime.parse(time), BRATISLAVA);
    }

    /** An override whose {@code mode} is {@code on}: available for its span. */
    private static Interval modeOn(String from, String to, long id, String note) {
        return new Interval(Instant.parse(from), Instant.parse(to), true,
                ResourceScheduleCalculator.SOURCE_OVERRIDE, note, id);
    }

    /** An override whose {@code mode} is {@code off}: not available for its span. */
    private static Interval modeOff(String from, String to, long id, String note) {
        return new Interval(Instant.parse(from), Instant.parse(to), false,
                ResourceScheduleCalculator.SOURCE_OVERRIDE, note, id);
    }

    /**
     * Monday 2026-11-23, 10:00 in Europe/Bratislava (09:00 UTC) — the pinned now of the
     * override tests, as a {@link Clock}.
     *
     * <p>The override tests take their "now" from a clock rather than from a
     * {@code ZonedDateTime} they build by hand, because that is the seam production uses:
     * {@code ResourceAvailabilityService} is given a {@code Clock} bean, so a test that
     * hands the calculator a fixed one exercises the path the running service takes. A
     * Monday morning is also a day with no DST changeover in this zone, so the wall clock
     * and the instant agree and an assertion here has exactly one answer.
     */
    private static final Clock MONDAY_10 =
            Clock.fixed(Instant.parse("2026-11-23T09:00:00Z"), BRATISLAVA);

    /** A fixed clock at a named wall-clock reading — the clock form of {@link #at}. */
    private static Clock clockAt(String date, String time) {
        return Clock.fixed(at(date, time).toInstant(), BRATISLAVA);
    }

    private static Evaluation week(String date, String time) {
        return ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN, TWENTY_ONE_THIRTY,
                BRATISLAVA, List.of(), at(date, time),
                ResourceScheduleCalculator.DEFAULT_TRANSITIONS);
    }

    // ── the week ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Mon-Fri 07:00-21:30 in Europe/Bratislava")
    class Week {

        @Test
        void wednesdayMorningIsInsideTheWindow() {
            Evaluation evaluation = week("2026-11-25", "10:00");   // a Wednesday
            assertThat(evaluation.configured()).isTrue();
            assertThat(evaluation.inWindow()).isTrue();
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_AVAILABLE);
            assertThat(evaluation.scheduledOff()).isFalse();
            assertThat(evaluation.reason()).isEqualTo(ResourceScheduleCalculator.REASON_SCHEDULE);
        }

        @Test
        void theNextFlipsAreCloseThenOpenUntilTheWeekend() {
            Evaluation evaluation = week("2026-11-25", "10:00");
            List<Transition> flips = evaluation.transitions();
            assertThat(flips).hasSize(ResourceScheduleCalculator.DEFAULT_TRANSITIONS);
            assertThat(flips).extracting(Transition::kind)
                    .containsExactly("close", "open", "close", "open", "close", "open", "close");
            // 21:30 Wed, 07:00 Thu, 21:30 Thu, 07:00 Fri, 21:30 Fri, then Monday: the
            // weekend is a gap, so the sixth flip is Monday 07:00 and not Saturday.
            assertThat(flips).extracting(t -> t.at().toString())
                    .containsExactly(
                            "2026-11-25T20:30:00Z",   // 21:30 +01:00
                            "2026-11-26T06:00:00Z",   // 07:00 +01:00
                            "2026-11-26T20:30:00Z",
                            "2026-11-27T06:00:00Z",
                            "2026-11-27T20:30:00Z",
                            "2026-11-30T06:00:00Z",   // Monday, after a two-day gap
                            "2026-11-30T20:30:00Z");
            assertThat(flips).allSatisfy(f ->
                    assertThat(f.source()).isEqualTo(ResourceScheduleCalculator.SOURCE_SCHEDULE));
        }

        @Test
        void fridayNightIsScheduledOffAndTheNextOpeningIsMonday() {
            Evaluation evaluation = week("2026-11-27", "23:00");   // Friday, after close
            assertThat(evaluation.inWindow()).isFalse();
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_SCHEDULED_OFF);
            assertThat(evaluation.scheduledOff()).isTrue();
            assertThat(evaluation.transitions()).isNotEmpty();
            Transition next = evaluation.transitions().get(0);
            assertThat(next.kind()).isEqualTo("open");
            assertThat(next.at()).isEqualTo(Instant.parse("2026-11-30T06:00:00Z"));
        }

        @Test
        void saturdayIsStillOffAndSundayStillOpensMonday() {
            assertThat(week("2026-11-28", "12:00").inWindow()).isFalse();
            assertThat(week("2026-11-29", "12:00").transitions().get(0).at())
                    .isEqualTo(Instant.parse("2026-11-30T06:00:00Z"));
        }

        @Test
        void theWindowEdgesAreHalfOpen() {
            // 07:00 is inside, 21:30 is not: two touching windows are one continuous
            // span, which is what lets an override extend a window without a flip at the
            // seam.
            assertThat(week("2026-11-25", "07:00").inWindow()).isTrue();
            assertThat(week("2026-11-25", "21:30").inWindow()).isFalse();
        }

        @Test
        void everyDaySpecSelectsTheDaysItSays() {
            assertThat(ResourceScheduleCalculator.parseDays("Mon-Fri"))
                    .isEqualTo(EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY,
                            DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY));
            assertThat(ResourceScheduleCalculator.parseDays("Mon,Wed,Fri"))
                    .isEqualTo(EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY,
                            DayOfWeek.FRIDAY));
            assertThat(ResourceScheduleCalculator.parseDays("sat,SUN"))
                    .isEqualTo(EnumSet.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY));
            // A range may wrap the end of the week.
            assertThat(ResourceScheduleCalculator.parseDays("Fri-Mon"))
                    .isEqualTo(EnumSet.of(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY,
                            DayOfWeek.SUNDAY, DayOfWeek.MONDAY));
            assertThat(ResourceScheduleCalculator.parseDays("monday-wednesday"))
                    .isEqualTo(EnumSet.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY,
                            DayOfWeek.WEDNESDAY));
        }

        @Test
        void normalisationKeepsWhatTheCallerWroteReadable() {
            assertThat(ResourceScheduleCalculator.normalizeDays("mon-fri, Sat"))
                    .isEqualTo("Mon-Fri,Sat");
        }
    }

    // ── across midnight ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("a window that crosses midnight: 22:00-06:00")
    class Midnight {

        private final List<Interval> none = List.of();

        private Evaluation night(String date, String time) {
            return ResourceScheduleCalculator.evaluate(MON_FRI, LocalTime.of(22, 0),
                    LocalTime.of(6, 0), BRATISLAVA, none, at(date, time),
                    ResourceScheduleCalculator.DEFAULT_TRANSITIONS);
        }

        @Test
        void lateMondayNightIsInsideTheWindowThatOpenedMonday() {
            Evaluation evaluation = night("2026-11-23", "23:30");
            assertThat(evaluation.inWindow()).isTrue();
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_AVAILABLE);
        }

        @Test
        void earlyTuesdayMorningBelongsToMondaysWindow() {
            Evaluation evaluation = night("2026-11-24", "05:00");
            assertThat(evaluation.inWindow()).isTrue();
            // The close is Tuesday 06:00, and the next open is Tuesday 22:00 — not
            // Wednesday: the window that covers 05:00 is Monday's, and it ends today.
            assertThat(evaluation.transitions()).extracting(t -> t.at().toString())
                    .startsWith("2026-11-24T05:00:00Z", "2026-11-24T21:00:00Z");
        }

        @Test
        void tuesdayMorningAfterTheCloseIsOffUntilTuesdayEvening() {
            Evaluation evaluation = night("2026-11-24", "07:00");
            assertThat(evaluation.inWindow()).isFalse();
            assertThat(evaluation.scheduledOff()).isTrue();
            assertThat(evaluation.transitions().get(0).at())
                    .isEqualTo(Instant.parse("2026-11-24T21:00:00Z"));
            assertThat(evaluation.transitions().get(0).kind()).isEqualTo("open");
        }

        @Test
        void aFridayNightWindowReachesSaturdayMorningAndThenGoesToMonday() {
            Evaluation evaluation = night("2026-11-27", "23:30");   // Friday night
            assertThat(evaluation.inWindow()).isTrue();
            assertThat(evaluation.transitions()).extracting(t -> t.at().toString())
                    .startsWith("2026-11-28T05:00:00Z");            // Sat 06:00 close
            assertThat(week("2026-11-28", "12:00").transitions().get(0).at())
                    .isEqualTo(Instant.parse("2026-11-30T06:00:00Z"));
        }

    }

    // ── overrides ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("an override changes the window — its mode decides")
    class Overrides {

        // Every evaluation here takes a Clock, never a wall clock of its own. The pinned
        // Monday 10:00 (MONDAY_10) is the case the director's rule names: an override
        // inside the window with mode=off, and an override outside the window with
        // mode=on, each answered at an instant that cannot move under the test.

        @Test
        void anOffOverrideInsideTheWindowNamesTheStateOverrideOff() {
            // Monday 10:00 is inside the Mon-Fri 07:00-21:30 window and an override whose
            // mode is off covers it. `override_off`, not `scheduled_off` — the window would
            // have been open right now, and it is the exception that says otherwise.
            List<Interval> overrides = List.of(
                    modeOff("2026-11-23T09:00:00Z", "2026-11-23T11:00:00Z", 2L, "údržba"));
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, overrides, MONDAY_10, 7);
            assertThat(evaluation.inWindow()).isFalse();
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_OVERRIDE_OFF);
            assertThat(evaluation.reason()).isEqualTo(ResourceScheduleCalculator.REASON_OVERRIDE);
            assertThat(evaluation.activeOverride()).isNotNull();
            assertThat(evaluation.activeOverride().overrideId()).isEqualTo(2L);
            assertThat(evaluation.activeOverride().open()).isFalse();
        }

        @Test
        void theTransitionsRespectTheModeOfTheOverride() {
            // The same Monday morning: an off-override 10:00-12:00 inside a window that
            // runs to 21:30. The flips a caller is told about are the override's own and
            // in the order its mode implies — back ON at its end, then the window's close.
            // An implementation that read the override as "always widens the window" would
            // emit close-then-open here and be wrong in the direction that matters.
            List<Interval> overrides = List.of(
                    modeOff("2026-11-23T09:00:00Z", "2026-11-23T11:00:00Z", 2L, "údržba"));
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, overrides, MONDAY_10, 7);
            assertThat(evaluation.transitions()).extracting(t -> t.at().toString())
                    .startsWith("2026-11-23T11:00:00Z", "2026-11-23T20:30:00Z",
                            "2026-11-24T06:00:00Z");
            assertThat(evaluation.transitions()).extracting(t -> t.kind())
                    .startsWith("open", "close", "open");
            assertThat(evaluation.transitions().get(0).source())
                    .isEqualTo(ResourceScheduleCalculator.SOURCE_OVERRIDE);
            assertThat(evaluation.transitions().get(0).note()).isEqualTo("údržba");
            assertThat(evaluation.transitions().get(1).source())
                    .isEqualTo(ResourceScheduleCalculator.SOURCE_SCHEDULE);
        }

        @Test
        void anOnOverrideOutsideTheWindowContributesItsOwnTwoFlips() {
            // Saturday: the plan says nothing is open, so the only flips in the answer are
            // the on-override's — down at its end, then Monday's opening.
            List<Interval> overrides = List.of(
                    modeOn("2026-11-28T08:00:00Z", "2026-11-28T10:00:00Z", 3L, "výpomoc"));
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, overrides,
                    Clock.fixed(Instant.parse("2026-11-28T09:00:00Z"), BRATISLAVA), 7);
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_OVERRIDE_ON);
            assertThat(evaluation.transitions()).extracting(t -> t.at().toString())
                    .startsWith("2026-11-28T10:00:00Z", "2026-11-30T06:00:00Z");
            assertThat(evaluation.transitions()).extracting(t -> t.kind())
                    .startsWith("close", "open");
            assertThat(evaluation.transitions().get(0).source())
                    .isEqualTo(ResourceScheduleCalculator.SOURCE_OVERRIDE);
            assertThat(evaluation.transitions().get(0).note()).isEqualTo("výpomoc");
        }

        @Test
        void anOnOverrideExtendsTheWindowWithoutLeavingAGap() {
            // window closes 21:30, an on-override starts 21:30 → one continuous span to
            // 23:00.
            List<Interval> overrides = List.of(
                    modeOn("2026-11-25T20:30:00Z", "2026-11-25T22:00:00Z", 1L, "dnes do 23:00"));
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, overrides, clockAt("2026-11-25", "22:00"), 7);
            assertThat(evaluation.inWindow()).isTrue();
            assertThat(evaluation.reason()).isEqualTo(ResourceScheduleCalculator.REASON_OVERRIDE);
            assertThat(evaluation.activeOverride()).isNotNull();
            assertThat(evaluation.activeOverride().note()).isEqualTo("dnes do 23:00");
            // No flip at 21:30: the seam is continuous. The next flip is 23:00.
            assertThat(evaluation.transitions()).extracting(t -> t.at().toString())
                    .startsWith("2026-11-25T22:00:00Z", "2026-11-26T06:00:00Z");
            assertThat(evaluation.transitions().get(0).kind()).isEqualTo("close");
            assertThat(evaluation.transitions().get(0).source())
                    .isEqualTo(ResourceScheduleCalculator.SOURCE_OVERRIDE);
            assertThat(evaluation.transitions().get(0).note()).isEqualTo("dnes do 23:00");
        }

        @Test
        void anOnOverrideOutsideTheWindowMakesTheResourceAvailableAnyway() {
            // Saturday, and the schedule says Mon-Fri: an on-override on Saturday is the
            // only reason anything is available.
            List<Interval> overrides = List.of(
                    modeOn("2026-11-28T08:00:00Z", "2026-11-28T10:00:00Z", 3L, "výpomoc"));
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, overrides, clockAt("2026-11-28", "10:00"), 7);
            assertThat(evaluation.inWindow()).isTrue();
            // `override_on`, never `available`: the up-ness is borrowed from the override
            // and it ends when the override ends. `available` would claim the plan says so.
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_OVERRIDE_ON);
            assertThat(evaluation.reason()).isEqualTo(ResourceScheduleCalculator.REASON_OVERRIDE);
        }

        @Test
        void overlappingOverridesAreDecidedByTheOneCreatedLast() {
            List<Interval> overrides = List.of(
                    modeOn("2026-11-25T09:00:00Z", "2026-11-25T12:00:00Z", 1L, "stará"),
                    modeOff("2026-11-25T10:00:00Z", "2026-11-25T13:00:00Z", 2L, "nová"));
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, overrides, clockAt("2026-11-25", "11:30"), 7);
            assertThat(evaluation.inWindow()).isFalse();
            // The newest covering override is the one whose mode is off, and it is the one
            // that gets to name the state.
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_OVERRIDE_OFF);
            assertThat(evaluation.activeOverride().overrideId()).isEqualTo(2L);
            assertThat(evaluation.activeOverride().note()).isEqualTo("nová");
        }

        @Test
        void anExpiredOverrideChangesNothing() {
            // The repository does not return it, and the calculator would not apply it
            // either: an interval that ended in the past covers no instant after `now`.
            List<Interval> overrides = List.of(
                    modeOn("2026-11-24T20:00:00Z", "2026-11-24T22:00:00Z", 4L, "včera"));
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, overrides, clockAt("2026-11-25", "23:00"), 7);
            assertThat(evaluation.inWindow()).isFalse();
            // An override that is over does not get to name the state any more, so the
            // window does, and the window is shut: `scheduled_off`.
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_SCHEDULED_OFF);
            assertThat(evaluation.reason()).isEqualTo(ResourceScheduleCalculator.REASON_SCHEDULE);
            // Wednesday 23:00: the next opening is Thursday morning, and the expired
            // override is not what reopens it.
            assertThat(evaluation.transitions()).extracting(t -> t.at().toString())
                    .startsWith("2026-11-26T06:00:00Z");
            assertThat(evaluation.transitions().get(0).source())
                    .isEqualTo(ResourceScheduleCalculator.SOURCE_SCHEDULE);
        }

        @Test
        void aFixedClockAndAnExplicitInstantAskTheSameQuestion() {
            // The Clock overload is a seam, not a second implementation. If the two forms
            // disagreed, a test could be green about a path production never takes — the
            // service hands the calculator an instant it derived from the clock.
            List<Interval> overrides = List.of(
                    modeOff("2026-11-23T09:00:00Z", "2026-11-23T11:00:00Z", 2L, "údržba"));
            Evaluation byClock = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, overrides, MONDAY_10, 7);
            Evaluation byInstant = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, overrides,
                    MONDAY_10.instant().atZone(BRATISLAVA), 7);
            assertThat(byClock).usingRecursiveComparison().isEqualTo(byInstant);
        }
    }

    // ── scheduled_off is not offline ──────────────────────────────────────────

    @Nested
    @DisplayName("scheduled_off is a derived state, not a measurement")
    class ScheduledOff {

        @Test
        void outOfWindowIsReportedAsScheduledOffAndNeverAsOffline() {
            Evaluation evaluation = week("2026-11-28", "12:00");   // Saturday
            assertThat(evaluation.state()).isEqualTo("scheduled_off");
            assertThat(evaluation.scheduledOff()).isTrue();
            // The calculator has no vocabulary for a measurement. `offline` would claim
            // something was probed; nothing here probes anything (MR2's adapter might).
            assertThat(ResourceScheduleCalculator.STATE_AVAILABLE).isNotEqualTo("offline");
            assertThat(ResourceScheduleCalculator.STATE_SCHEDULED_OFF).isNotEqualTo("offline");
            assertThat(evaluation.reason()).isEqualTo("schedule");
        }

        @Test
        void theStateDictionaryIsExactlyTheCardsFourWords() {
            // The director's first consumer branches on these strings, so the words are
            // the contract — pinned as values, not as constant names that could be
            // renamed into a different vocabulary without anyone noticing.
            assertThat(ResourceScheduleCalculator.STATE_AVAILABLE).isEqualTo("available");
            assertThat(ResourceScheduleCalculator.STATE_SCHEDULED_OFF).isEqualTo("scheduled_off");
            assertThat(ResourceScheduleCalculator.STATE_OVERRIDE_ON).isEqualTo("override_on");
            assertThat(ResourceScheduleCalculator.STATE_OVERRIDE_OFF).isEqualTo("override_off");
            // The window vocabulary this replaced is gone, not kept as a second spelling.
            assertThat(List.of(ResourceScheduleCalculator.STATE_AVAILABLE,
                    ResourceScheduleCalculator.STATE_SCHEDULED_OFF,
                    ResourceScheduleCalculator.STATE_OVERRIDE_ON,
                    ResourceScheduleCalculator.STATE_OVERRIDE_OFF))
                    .doesNotContain("in_window", "out_of_window");
        }

        @Test
        void noScheduleMeansAlwaysAvailableNotNeverAvailable() {
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(null, null, null,
                    BRATISLAVA, List.of(), at("2026-11-25", "03:00"), 7);
            assertThat(evaluation.configured()).isFalse();
            assertThat(evaluation.inWindow()).isTrue();
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_AVAILABLE);
            assertThat(evaluation.scheduledOff()).isFalse();
            assertThat(evaluation.reason()).isEqualTo(ResourceScheduleCalculator.REASON_NOT_CONFIGURED);
            assertThat(evaluation.transitions()).isEmpty();
        }

        @Test
        void noScheduleWithAnOffOverrideIsStillOffForThatSpan() {
            List<Interval> overrides = List.of(
                    modeOff("2026-11-25T08:00:00Z", "2026-11-25T10:00:00Z", 5L, "údržba"));
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(null, null, null,
                    BRATISLAVA, overrides, at("2026-11-25", "09:00"), 7);
            assertThat(evaluation.inWindow()).isFalse();
            // With no schedule there is no window to blame, so the only word for this is
            // the override's own: `override_off`.
            assertThat(evaluation.state()).isEqualTo(ResourceScheduleCalculator.STATE_OVERRIDE_OFF);
            assertThat(evaluation.reason()).isEqualTo(ResourceScheduleCalculator.REASON_OVERRIDE);
            assertThat(evaluation.transitions().get(0).at())
                    .isEqualTo(Instant.parse("2026-11-25T10:00:00Z"));
        }

        @Test
        void theTransitionCountIsBoundedByTheLimitAskedFor() {
            Evaluation evaluation = ResourceScheduleCalculator.evaluate(MON_FRI, SEVEN,
                    TWENTY_ONE_THIRTY, BRATISLAVA, List.of(), at("2026-11-25", "10:00"), 2);
            assertThat(evaluation.transitions()).hasSize(2);
        }
    }

    // ── DST ───────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("a daylight-saving changeover")
    class DaylightSaving {

        /**
         * Europe/Bratislava springs forward on the last Sunday of March 2026: at 02:00
         * the clock becomes 03:00. A window that reads "01:30 to 03:30" on that day is
         * one real hour long, and on the Saturday before it is two.
         */
        @Test
        void theSpringForwardDayIsOneRealHourNotTwo() {
            List<Transition> flips = ResourceScheduleCalculator.evaluate("Sun",
                    LocalTime.of(1, 30), LocalTime.of(3, 30), BRATISLAVA, List.of(),
                    at("2026-03-29", "00:00"), 2).transitions();
            assertThat(flips).hasSize(2);
            assertThat(Duration.between(flips.get(0).at(), flips.get(1).at()))
                    .isEqualTo(Duration.ofHours(1));
        }

        @Test
        void theDayBeforeTheChangeoverIsTwoRealHours() {
            List<Transition> flips = ResourceScheduleCalculator.evaluate("Sat",
                    LocalTime.of(1, 30), LocalTime.of(3, 30), BRATISLAVA, List.of(),
                    at("2026-03-28", "00:00"), 2).transitions();
            assertThat(flips).hasSize(2);
            assertThat(Duration.between(flips.get(0).at(), flips.get(1).at()))
                    .isEqualTo(Duration.ofHours(2));
        }

        @Test
        void theOffsetOfTheRenderingFollowsTheDay() {
            // The instant is UTC; the wall clock carries the offset of that day. This is
            // the pair a caller reads, and it is why both are returned.
            Evaluation evaluation = ResourceScheduleCalculator.evaluate("Sun",
                    LocalTime.of(1, 30), LocalTime.of(3, 30), BRATISLAVA, List.of(),
                    at("2026-03-29", "00:00"), 2);
            assertThat(evaluation.transitions().get(0).at())
                    .isEqualTo(Instant.parse("2026-03-29T00:30:00Z"));   // 01:30 +01:00
            assertThat(evaluation.transitions().get(1).at())
                    .isEqualTo(Instant.parse("2026-03-29T01:30:00Z"));   // 03:30 +02:00
        }
    }

    // ── parsing ───────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("a bad value is refused by name, with the value in the message")
    class Parsing {

        @Test
        void anUnknownDayNamesTheTokenAndTheAcceptedSpellings() {
            assertThatThrownBy(() -> ResourceScheduleCalculator.parseDays("Mon-Xyz"))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("'Xyz' is not a day name")
                    .hasMessageContaining("Mon, Tue, Wed, Thu, Fri, Sat, Sun");
        }

        @Test
        void anEmptyEntryIsRefusedRatherThanReadAsEveryDay() {
            assertThatThrownBy(() -> ResourceScheduleCalculator.parseDays("Mon,,Fri"))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("empty entry");
        }

        @Test
        void aRangeWithTwoDashesIsRefused() {
            assertThatThrownBy(() -> ResourceScheduleCalculator.parseDays("Mon-Wed-Fri"))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("more than one '-'");
        }

        @Test
        void anEmptyDaySetIsRefused() {
            assertThatThrownBy(() -> ResourceScheduleCalculator.parseDays("  "))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("days is required");
        }

        @Test
        void aTimeWithoutALeadingZeroIsNotATimeOfThisApi() {
            assertThatThrownBy(() -> ResourceScheduleCalculator.parseTime("7:00", "from"))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("from '7:00' is not a time of day");
        }

        @Test
        void aMissingTimeIsRefusedWithItsFieldName() {
            assertThatThrownBy(() -> ResourceScheduleCalculator.parseTime(null, "to"))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("to is required");
        }

        @Test
        void anUnknownZoneIsRefusedAndNeverFallsBackToTheServerZone() {
            assertThatThrownBy(() -> ResourceScheduleCalculator.parseZone("Europe/Bratislav"))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("not a valid time zone id");
            assertThat(ResourceScheduleCalculator.parseZone("Europe/Bratislava"))
                    .isEqualTo(BRATISLAVA);
            assertThat(ResourceScheduleCalculator.parseZone(null)).isEqualTo(ZoneId.of("UTC"));
        }

        @Test
        void anOffsetAwareTimeIsAnInstantAndANaiveOneIsReadInTheResourcesZone() {
            Instant withOffset = ResourceScheduleCalculator.parseInstant(
                    "2026-11-25T23:00:00+01:00", BRATISLAVA, "to");
            Instant naive = ResourceScheduleCalculator.parseInstant(
                    "2026-11-25T23:00:00", BRATISLAVA, "to");
            Instant withZ = ResourceScheduleCalculator.parseInstant(
                    "2026-11-25T22:00:00Z", BRATISLAVA, "to");
            assertThat(withOffset).isEqualTo(withZ);
            assertThat(naive).isEqualTo(withZ);
        }

        @Test
        void aNaiveTimeReadInUTCIsADifferentInstantThanOneReadInBratislava() {
            // The fallback zone is not cosmetic: it is the difference between 23:00 here
            // and 23:00 in Greenwich, and the caller is told which one was used.
            assertThat(ResourceScheduleCalculator.parseInstant("2026-11-25T23:00:00",
                    BRATISLAVA, "to"))
                    .isNotEqualTo(ResourceScheduleCalculator.parseInstant("2026-11-25T23:00:00",
                            ZoneId.of("UTC"), "to"));
        }

        @Test
        void aDateOrAWordIsNotADateTime() {
            assertThatThrownBy(() -> ResourceScheduleCalculator.parseInstant("2026-11-25",
                    BRATISLAVA, "to"))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("'2026-11-25' is not a date-time");
            assertThatThrownBy(() -> ResourceScheduleCalculator.parseInstant("tomorrow",
                    BRATISLAVA, "to"))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("is not a date-time");
        }

        @Test
        void canonicalTimeKeepsTheFormTheParserAccepts() {
            assertThat(ResourceScheduleCalculator.canonicalTime(LocalTime.of(7, 0)))
                    .isEqualTo("07:00");
            assertThat(ResourceScheduleCalculator.canonicalTime(LocalTime.of(21, 30)))
                    .isEqualTo("21:30");
        }
    }
}
