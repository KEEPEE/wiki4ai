package com.wiki4ai.service;

import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.service.ResourceScheduleCalculator.Interval;
import com.wiki4ai.service.ResourceScheduleCalculator.Transition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The boundary half of {@link ResourceScheduleCalculator}: which flips fall inside a named
 * interval of time. WIKI4AI-251 MR2 added {@code boundariesWithin} for one question —
 * "what is about to open or close within two minutes of now" — and the sweep an adapter
 * polls is only as correct as this method.
 *
 * <h2>Why this is a separate class and not more cases in the MR1 test</h2>
 * {@code evaluate} answers "what is the state, and what comes next after now" over a
 * 60-day horizon. {@code boundariesWithin} answers "which flips fall between these two
 * instants", in both directions — including the past. Those are different questions with
 * different edge rules, and the edges are the whole content of the second one: a sweep
 * that misses a boundary by one second is a machine that does not wake up.
 *
 * <h2>The edges pinned here</h2>
 * <ul>
 *   <li>the interval is <b>closed</b>: a boundary exactly at either end is reported;</li>
 *   <li>the past half matters: a flip two minutes ago is reported, because an adapter
 *       polling every minute and a boundary landing between two polls is the ordinary
 *       case, not a corner;</li>
 *   <li>a subject with no schedule contributes no flip — its always-open span sits at
 *       {@link Instant#MIN} and {@link Instant#MAX}, and reporting those would be
 *       reporting the end of the world;</li>
 *   <li>a boundary that changes nothing is not a flip;</li>
 *   <li>an override edge is reported and says it came from an override.</li>
 * </ul>
 */
@DisplayName("ResourceScheduleCalculator.boundariesWithin: flips inside an interval")
class ResourceScheduleBoundaryTest {

    private static final ZoneId BRATISLAVA = ZoneId.of("Europe/Bratislava");
    private static final ZoneId UTC = ZoneId.of("UTC");

    private static final int LIMIT = 20;

    private static LocalTime time(String value) {
        return LocalTime.parse(value);
    }

    private static Interval modeOff(String from, String to, long id, String note) {
        return new Interval(Instant.parse(from), Instant.parse(to), false,
                ResourceScheduleCalculator.SOURCE_OVERRIDE, note, id);
    }

    private static Interval modeOn(String from, String to, long id, String note) {
        return new Interval(Instant.parse(from), Instant.parse(to), true,
                ResourceScheduleCalculator.SOURCE_OVERRIDE, note, id);
    }

    /** Both ends of the interval as instants, so a test can say "±2 minutes around now". */
    private static Instant at(String iso) {
        return Instant.parse(iso);
    }

    @Nested
    @DisplayName("the interval is closed at both ends")
    class ClosedInterval {

        @Test
        void aBoundaryExactlyAtEitherEndIsReported() {
            // Mon-Sun 09:00-09:04 UTC, and the interval is 09:00-09:04. Both edges of the
            // window are exactly on the edges of the interval.
            List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("09:00"), time("09:04"), UTC, List.of(),
                    at("2026-11-23T09:00:00Z"), at("2026-11-23T09:04:00Z"), LIMIT);

            assertThat(flips).hasSize(2);
            assertThat(flips.get(0).at()).isEqualTo(at("2026-11-23T09:00:00Z"));
            assertThat(flips.get(0).kind()).isEqualTo(ResourceScheduleCalculator.KIND_OPEN);
            assertThat(flips.get(1).at()).isEqualTo(at("2026-11-23T09:04:00Z"));
            assertThat(flips.get(1).kind()).isEqualTo(ResourceScheduleCalculator.KIND_CLOSE);
        }

        @Test
        void oneSecondOutsideEitherEndIsNotReported() {
            List<Transition> before = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("08:59:59"), time("09:04"), UTC, List.of(),
                    at("2026-11-23T09:00:00Z"), at("2026-11-23T09:04:00Z"), LIMIT);
            assertThat(before)
                    .as("the open edge at 08:59:59 is one second before the interval")
                    .extracting(Transition::at)
                    .containsExactly(at("2026-11-23T09:04:00Z"));

            List<Transition> after = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("09:00"), time("09:04:01"), UTC, List.of(),
                    at("2026-11-23T09:00:00Z"), at("2026-11-23T09:04:00Z"), LIMIT);
            assertThat(after)
                    .as("the close edge at 09:04:01 is one second after the interval")
                    .extracting(Transition::at)
                    .containsExactly(at("2026-11-23T09:00:00Z"));
        }

        @Test
        void thePastHalfOfTheIntervalIsPartOfTheAnswer() {
            // The reason the sweep asks about [now-2min, now+2min] and not [now, now+2min]:
            // an adapter that polls every minute cannot be expected to catch a boundary at
            // the instant it happens. A flip that already happened is reported with its
            // own `at`, which is what lets the adapter deduplicate on the fact.
            List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("08:58"), time("08:59"), UTC, List.of(),
                    at("2026-11-23T09:00:00Z").minusSeconds(120),
                    at("2026-11-23T09:00:00Z"), LIMIT);

            assertThat(flips).hasSize(2);
            assertThat(flips).extracting(Transition::at)
                    .containsExactly(at("2026-11-23T08:58:00Z"), at("2026-11-23T08:59:00Z"));
        }

        @Test
        void anIntervalThatEndsBeforeItStartsHasNoAnswerRatherThanAFalseOne() {
            assertThat(ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("09:00"), time("17:00"), UTC, List.of(),
                    at("2026-11-23T09:00:00Z"), at("2026-11-23T08:00:00Z"), LIMIT))
                    .isEmpty();
        }

        @Test
        void aMissingEndIsAFourHundredAndNotAnEmptyAnswer() {
            // An empty list here would mean "nothing is due", which is a statement about
            // the world. A caller that forgot to pass an end must not be allowed to make
            // that statement.
            assertThatThrownBy(() -> ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("09:00"), time("17:00"), UTC, List.of(),
                    at("2026-11-23T09:00:00Z"), null, LIMIT))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("windowStart and windowEnd are required");
        }
    }

    @Nested
    @DisplayName("what contributes a boundary, and what does not")
    class Contributors {

        @Test
        void aSubjectWithNoScheduleContributesNoFlipAtAll() {
            // daysSpec == null means "around the clock". Its span runs from MIN to MAX, and
            // those are outside any interval a caller can name — so the honest answer is
            // that nothing opens or closes, not that the world ends.
            assertThat(ResourceScheduleCalculator.boundariesWithin(
                    null, null, null, UTC, List.of(),
                    at("2026-11-23T08:58:00Z"), at("2026-11-23T09:02:00Z"), LIMIT))
                    .isEmpty();
        }

        @Test
        void anOverrideEdgeIsReportedAndSaysWhereItCameFrom() {
            // The recurring window is open all day; an 'off' override shuts it at 09:01.
            // The effective window closes there, and the sweep has to know that the reason
            // is an operator's instruction and not the plan.
            List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("00:00"), time("23:59:59"), UTC,
                    List.of(modeOff("2026-11-23T09:01:00Z", "2026-11-23T12:00:00Z", 7L,
                            "maintenance")),
                    at("2026-11-23T08:58:00Z"), at("2026-11-23T09:02:00Z"), LIMIT);

            assertThat(flips).hasSize(1);
            assertThat(flips.get(0).at()).isEqualTo(at("2026-11-23T09:01:00Z"));
            assertThat(flips.get(0).kind()).isEqualTo(ResourceScheduleCalculator.KIND_CLOSE);
            assertThat(flips.get(0).source()).isEqualTo(ResourceScheduleCalculator.SOURCE_OVERRIDE);
            assertThat(flips.get(0).note()).isEqualTo("maintenance");
        }

        @Test
        void anOnOverrideWideningAGapInTheScheduleIsAnOpenFlip() {
            // The recurring window is Mon-Fri; the override opens Saturday morning. The
            // flip is real and it is an opening, which is what "widened" means in MR1's
            // vocabulary — an on override adds availability where the plan had none.
            List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Fri", time("09:00"), time("17:00"), UTC,
                    List.of(modeOn("2026-11-21T09:00:00Z", "2026-11-21T12:00:00Z", 8L, "okno")),
                    at("2026-11-21T08:58:00Z"), at("2026-11-21T09:02:00Z"), LIMIT);

            assertThat(flips).extracting(Transition::at, Transition::kind)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(
                            at("2026-11-21T09:00:00Z"),
                            ResourceScheduleCalculator.KIND_OPEN));
        }

        @Test
        void anOnOverrideInsideAnOffOverrideDoesNotReopenAnything() {
            // Precedence, pinned rather than assumed: an off override blocks whatever else
            // says the window is open, so an on override that sits inside one produces no
            // flip. This is MR1's span algebra, and the sweep inherits it instead of
            // inventing a second rule for the same two rows — a second rule would mean the
            // schedule endpoint and the adapter disagreeing about the same override pair.
            List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("00:00"), time("23:59:59"), UTC,
                    List.of(modeOff("2026-11-23T08:00:00Z", "2026-11-23T12:00:00Z", 7L, "off"),
                            modeOn("2026-11-23T09:01:30Z", "2026-11-23T10:00:00Z", 8L, "okno")),
                    at("2026-11-23T08:58:00Z"), at("2026-11-23T09:02:00Z"), LIMIT);

            assertThat(flips).isEmpty();
        }

        @Test
        void aBoundaryThatChangesNothingIsNotAFlip() {
            // A window 09:00-09:01 and another 09:01-09:02: at 09:01 the state is open on
            // both sides. Reporting it would tell an adapter to stop a machine that is
            // about to keep running.
            List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("09:00"), time("09:01"), UTC,
                    List.of(modeOn("2026-11-23T09:01:00Z", "2026-11-23T09:02:00Z", 9L, null)),
                    at("2026-11-23T08:58:00Z"), at("2026-11-23T09:02:00Z"), LIMIT);

            assertThat(flips).extracting(Transition::at)
                    .as("09:01 is open before and open after, so it is not a flip")
                    .containsExactly(at("2026-11-23T09:00:00Z"), at("2026-11-23T09:02:00Z"));
        }

        @Test
        void aWindowWrittenForOneDayHasItsCloseOnTheDayAfter() {
            // Two facts at once, and both are needed for a sweep to be correct. The window
            // 22:00-06:00 belongs to Monday, and its close belongs to Tuesday. And the
            // interval here is entirely inside Tuesday, so a day expansion anchored on
            // "today" rather than on the interval ±1 day would not have generated Monday's
            // window at all and would have answered "nothing is closing".
            List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(
                    "Mon", time("22:00"), time("06:00"), BRATISLAVA, List.of(),
                    at("2026-11-24T04:58:00Z"), at("2026-11-24T05:02:00Z"), LIMIT);

            assertThat(flips).hasSize(1);
            assertThat(flips.get(0).at()).isEqualTo(at("2026-11-24T05:00:00Z"));
            assertThat(flips.get(0).kind()).isEqualTo(ResourceScheduleCalculator.KIND_CLOSE);
        }
    }

    @Nested
    @DisplayName("the limit, and DST")
    class LimitAndDst {

        @Test
        void theLimitCapsTheAnswerAndKeepsTheEarliest() {
            List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("09:00"), time("09:01:30"), UTC, List.of(),
                    at("2026-11-23T09:00:00Z"), at("2026-11-23T09:02:00Z"), 1);

            assertThat(flips).hasSize(1);
            assertThat(flips.get(0).at()).isEqualTo(at("2026-11-23T09:00:00Z"));
        }

        @Test
        void theBoundariesAreRealInstantsAcrossTheSpringForward() {
            // 2026-03-29 is the night the European clocks jump: 01:59 local is followed by
            // 03:00 local. A window written "01:30-03:30" reads as two hours on the wall and
            // is one real hour long: the open edge is 00:30Z (CET, UTC+1) and the close edge
            // is 01:30Z (CEST, UTC+2). A sweep that computed boundaries by adding a Duration
            // to a wall-clock time would put the close an hour late on this day and an hour
            // early on the day the clocks fall back.
            List<Transition> flips = ResourceScheduleCalculator.boundariesWithin(
                    "Mon-Sun", time("01:30"), time("03:30"), BRATISLAVA, List.of(),
                    at("2026-03-29T00:28:00Z"), at("2026-03-29T01:32:00Z"), LIMIT);

            assertThat(flips).extracting(Transition::at, Transition::kind)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple(at("2026-03-29T00:30:00Z"),
                                    ResourceScheduleCalculator.KIND_OPEN),
                            org.assertj.core.groups.Tuple.tuple(at("2026-03-29T01:30:00Z"),
                                    ResourceScheduleCalculator.KIND_CLOSE));
        }
    }
}
