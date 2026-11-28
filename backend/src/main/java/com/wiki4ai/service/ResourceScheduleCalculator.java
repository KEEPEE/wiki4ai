package com.wiki4ai.service;

import com.wiki4ai.exception.BadRequestException;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The schedule arithmetic of WIKI4AI-251 MR1: given a recurring window, a set of
 * temporary overrides and one instant, answer "is it up now" and "what flips next".
 *
 * <p>Pure on purpose — no Spring, no repository, no entity. Every input is a
 * {@code java.time} value or a record, so the four behaviours the card asks to be
 * proven (a window crossing midnight, a Mon-Fri week, an override that changes the
 * window, and {@code scheduled_off} being a different fact from {@code offline}) are
 * unit-testable without a database, and are, in {@code ResourceScheduleCalculatorTest}.
 *
 * <h2>Why every comparison is an {@link Instant} built through {@link ZonedDateTime}</h2>
 * A schedule is written in wall clock ("07:00 in Europe/Bratislava") but it has to be
 * compared against a real moment. The only correct bridge between the two is
 * {@code ZonedDateTime.of(date, time, zone)}: it resolves a wall-clock reading to an
 * instant, and it is what makes a DST changeover come out right. A fixed
 * {@code Duration} from the start of a day would put a window an hour off on the two
 * days a year the zone changes, and would do so silently. Once the boundaries are
 * instants, all merging and comparing is instant arithmetic.
 *
 * <h2>The model of an override</h2>
 * An override is an interval that states a direction: {@code mode=on} (available) or
 * {@code mode=off} (not available) — carried here as {@code Interval.open}, true for
 * {@code on}. The effective availability at an instant is <em>inside some on-interval</em>
 * and <em>not inside any off-interval</em>. That is a set expression, not a chain of ifs,
 * which is what makes overlapping overrides have one answer instead of an argument.
 * Whether the exception row is still open or has been closed out is a different fact and
 * lives on the row, not here: this class is handed only the intervals that apply.
 *
 * <h2>Overlap</h2>
 * When two overrides cover the same instant, the one created last wins. Merging their
 * meanings would be a guess; "the most recent instruction is the current one" is what an
 * operator means when they change their mind.
 *
 * <h2>Where {@code now} comes from</h2>
 * The arithmetic takes its instant as a parameter, so it never reads a clock of its own.
 * The {@link java.time.Clock} overload of {@link #evaluate} is the seam a test uses: pass
 * a {@code Clock.fixed(...)} and the answer stops depending on when the suite ran. The
 * service reaches the same seam through the injected {@code Clock} bean.
 *
 * <h2>The subject is not a resource — MR2 reuses this class as it stands</h2>
 * Every signature here takes {@code daysSpec}, {@code LocalTime}, {@code ZoneId} and
 * {@code Interval}s. No resource entity, no resource id, no repository appears anywhere
 * in the class. That was a deliberate property of MR1, and MR2 collects the dividend:
 * the same arithmetic answers the same question about an <b>actor</b>
 * ({@code ActorAvailabilityService}, the claim gate's {@code WINDOW_CLOSING} refusal and
 * the {@code window_closing} inbox stream all call it). A rename to something like
 * {@code AvailabilityCalculator} would touch every call site, every existing test name and
 * the compat snapshots of MR1 to say the thing the class javadoc already says — so the
 * name stays and this paragraph is the contract: <em>the class is subject-agnostic, and
 * the second subject is why.</em>
 */
public final class ResourceScheduleCalculator {

    /** Transitions the API returns when the caller does not ask for a number. */
    public static final int DEFAULT_TRANSITIONS = 7;

    /** Upper bound on the returned transitions; the card asks for "~7", not an unbounded list. */
    public static final int MAX_TRANSITIONS = 20;

    /**
     * How far ahead the horizon reaches. A weekly schedule produces two flips per matching
     * week, so 60 days always yields more than {@link #MAX_TRANSITIONS} for any non-empty
     * day set — the horizon is a bound on the work, not a limit on the answer.
     */
    public static final int HORIZON_DAYS = 60;

    /**
     * The derived-state vocabulary of the card, and the only four values
     * {@code ResourceScheduleDTO.state} ever holds. An active override names the answer
     * first; only when no override covers the instant does the recurring window name it.
     *
     * <ul>
     *   <li>{@code available} — inside the window, no override deciding;</li>
     *   <li>{@code scheduled_off} — outside the window, no override deciding. It is a
     *       plan's verdict, never a measurement, and the word {@code offline} does not
     *       exist in this class;</li>
     *   <li>{@code override_on} — an override covering the instant has {@code mode=on};</li>
     *   <li>{@code override_off} — an override covering the instant has {@code mode=off}.</li>
     * </ul>
     */
    public static final String STATE_AVAILABLE = "available";
    public static final String STATE_SCHEDULED_OFF = "scheduled_off";
    public static final String STATE_OVERRIDE_ON = "override_on";
    public static final String STATE_OVERRIDE_OFF = "override_off";

    public static final String REASON_SCHEDULE = "schedule";
    public static final String REASON_OVERRIDE = "override";
    public static final String REASON_NOT_CONFIGURED = "not_configured";

    public static final String KIND_OPEN = "open";
    public static final String KIND_CLOSE = "close";

    public static final String SOURCE_SCHEDULE = "schedule";
    public static final String SOURCE_OVERRIDE = "override";

    /** Accepted day names, lower-case, mapped to the canonical three-letter spelling. */
    private static final Map<String, DayOfWeek> DAY_NAMES = new LinkedHashMap<>();

    static {
        for (DayOfWeek day : DayOfWeek.values()) {
            String full = day.name().toLowerCase(Locale.ROOT);          // monday
            String abbr = full.substring(0, 3);                          // mon
            DAY_NAMES.put(abbr, day);
            DAY_NAMES.put(full, day);
        }
    }

    private ResourceScheduleCalculator() {
    }

    /**
     * One span of time that says whether the resource is available during it.
     * Half-open: {@code from} is inside, {@code to} is not — which is what makes two
     * intervals that touch ({@code 07:00-21:30}, {@code 21:30-23:00}) one continuous
     * window instead of a flip and a flip back at the same instant.
     */
    public record Interval(Instant from, Instant to, boolean open, String source, String note,
                           Long overrideId) {

        public boolean covers(Instant at) {
            return !at.isBefore(from) && at.isBefore(to);
        }
    }

    /** One computed flip of the effective availability. */
    public record Transition(Instant at, String kind, String source, String note) {
    }

    /** The answer for one instant, plus the flips that follow it. */
    public record Evaluation(boolean configured, boolean inWindow, String state,
                             boolean scheduledOff, String reason, Interval activeOverride,
                             List<Transition> transitions) {
    }

    // ── Parsing: every rejection names the field and shows what was sent ──────

    /**
     * Parse a day specification into the set of days it selects.
     * <p>
     * {@code Mon-Fri} is a range, inclusive at both ends, and it may wrap
     * ({@code Fri-Mon} selects Fri, Sat, Sun, Mon). Tokens are comma-separated, so
     * {@code Mon-Fri,Sat} is legal. Names are the three-letter or full English forms,
     * case-insensitive.
     *
     * @throws BadRequestException on an unknown name, an empty token or a malformed range
     */
    public static Set<DayOfWeek> parseDays(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new BadRequestException("days is required — e.g. 'Mon-Fri', 'Mon,Wed,Fri' "
                    + "or 'Sat,Sun'", "days");
        }
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        for (String raw : spec.split(",")) {
            String token = raw.trim();
            if (token.isEmpty()) {
                throw new BadRequestException("days '" + spec + "' has an empty entry — "
                        + "separate day names with a single comma", "days");
            }
            int dash = token.indexOf('-');
            if (dash < 0) {
                days.add(dayName(token, spec));
                continue;
            }
            if (token.indexOf('-', dash + 1) >= 0) {
                throw new BadRequestException("days range '" + token + "' has more than one "
                        + "'-' — a range is two day names, e.g. 'Mon-Fri'", "days");
            }
            DayOfWeek from = dayName(token.substring(0, dash), spec);
            DayOfWeek to = dayName(token.substring(dash + 1), spec);
            DayOfWeek day = from;
            // Inclusive walk; `to` before `from` wraps through the end of the week.
            while (true) {
                days.add(day);
                if (day == to) {
                    break;
                }
                day = DayOfWeek.of(day.getValue() % 7 + 1);
            }
        }
        return days;
    }

    private static DayOfWeek dayName(String token, String spec) {
        DayOfWeek day = DAY_NAMES.get(token.toLowerCase(Locale.ROOT));
        if (day == null) {
            throw new BadRequestException("days '" + spec + "': '" + token + "' is not a day "
                    + "name — use Mon, Tue, Wed, Thu, Fri, Sat, Sun (or their full names), "
                    + "optionally as a range like 'Mon-Fri'", "days");
        }
        return day;
    }

    /**
     * Normalise a day specification for storage: canonical case, canonical three-letter
     * names, tokens in the order the caller wrote them. The set of days is validated
     * first, so a stored string is always parseable.
     */
    public static String normalizeDays(String spec) {
        parseDays(spec);
        List<String> tokens = new ArrayList<>();
        for (String raw : spec.split(",")) {
            String token = raw.trim();
            int dash = token.indexOf('-');
            if (dash < 0) {
                tokens.add(canonicalDay(dayName(token, spec)));
            } else {
                tokens.add(canonicalDay(dayName(token.substring(0, dash), spec)) + "-"
                        + canonicalDay(dayName(token.substring(dash + 1), spec)));
            }
        }
        return String.join(",", tokens);
    }

    private static String canonicalDay(DayOfWeek day) {
        String full = day.name().substring(0, 1) + day.name().substring(1).toLowerCase(Locale.ROOT);
        return full.substring(0, 3);
    }

    /**
     * Parse a wall-clock time of day. {@code HH:mm} and {@code HH:mm:ss} are accepted;
     * anything else — {@code 7:00}, {@code 7am}, an empty string — is rejected with the
     * value in the message.
     */
    public static LocalTime parseTime(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException(field + " is required — a time of day like "
                    + "'07:00' or '21:30'", field);
        }
        try {
            return LocalTime.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new BadRequestException(field + " '" + raw + "' is not a time of day — "
                    + "expected HH:mm or HH:mm:ss, e.g. '07:00' or '21:30'", field);
        }
    }

    /** Canonical rendering of a time of day: {@code HH:mm}, seconds only when non-zero. */
    public static String canonicalTime(LocalTime time) {
        return time == null ? null : time.toString();
    }

    /**
     * Validate a zone id with {@code ZoneId.of}. An unknown id is a 400 that says so and
     * names the accepted form — never a silent fallback to the server's zone, which would
     * make every window in the ledger mean something different on a different host.
     */
    public static ZoneId parseZone(String raw) {
        if (raw == null || raw.isBlank()) {
            return ZoneId.of("UTC");
        }
        try {
            return ZoneId.of(raw.trim());
        } catch (DateTimeException e) {
            throw new BadRequestException("tz '" + raw + "' is not a valid time zone id — "
                    + "use an IANA name like 'Europe/Bratislava' or 'UTC'", "tz");
        }
    }

    /**
     * Parse an instant for an override.
     * <p>
     * An offset or a {@code Z} makes the value unambiguous and it is converted to UTC. A
     * naive date-time has no zone in it, so it is read as wall clock in
     * {@code fallbackZone} — the resource's availability zone, or UTC when the resource
     * has none. That is what "dnes do 23:00" means to whoever types it, and it is stated
     * in the 400 message, the DTO javadoc and the MCP tool docstring rather than left as
     * an implicit rule.
     */
    public static Instant parseInstant(String raw, ZoneId fallbackZone, String field) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException(field + " is required — an ISO 8601 date-time like "
                    + "'2026-11-25T23:00:00Z' or '2026-11-25T23:00:00+01:00'", field);
        }
        String value = raw.trim();
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeParseException ignored) {
            // not offset-aware; try the zone-qualified form, then naive
        }
        try {
            return ZonedDateTime.parse(value).toInstant();
        } catch (DateTimeParseException ignored) {
            // not zone-qualified; try naive
        }
        try {
            return LocalDateTime.parse(value).atZone(fallbackZone).toInstant();
        } catch (DateTimeParseException e) {
            throw new BadRequestException(field + " '" + raw + "' is not a date-time — "
                    + "expected ISO 8601 with an offset ('2026-11-25T23:00:00Z') or a naive "
                    + "date-time read in the resource's zone ('2026-11-25T23:00:00')", field);
        }
    }

    /** UTC {@code LocalDateTime} of an instant — the form the TIMESTAMP columns hold. */
    public static LocalDateTime toUtcLocal(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneId.of("UTC"));
    }

    // ── Evaluation ────────────────────────────────────────────────────────────

    /**
     * Compute the effective availability at the instant a {@link Clock} reads, and the
     * flips that follow.
     *
     * <p>The seam a test uses: {@code Clock.fixed(instant, zone)} makes the answer stop
     * depending on when the suite ran. The clock supplies the instant only — the window is
     * still read in {@code zone}, so a fixed clock in one zone and a fixed clock in
     * another at the same instant give the same answer.
     *
     * @param clock the clock whose instant to answer for
     */
    public static Evaluation evaluate(String daysSpec, LocalTime from, LocalTime to, ZoneId zone,
                                      List<Interval> overrides, Clock clock, int limit) {
        if (clock == null) {
            throw new BadRequestException("clock is required — the schedule is computed at an "
                    + "instant, and 'now' has to come from somewhere named", "clock");
        }
        return evaluate(daysSpec, from, to, zone, overrides, ZonedDateTime.now(clock), limit);
    }

    /**
     * Compute the effective availability at {@code now} and the flips that follow.
     *
     * @param daysSpec recurring days, or null when the resource has no schedule
     * @param from     wall-clock open of the recurring window (null when not configured)
     * @param to       wall-clock close, exclusive; before {@code from} crosses midnight
     * @param zone     the zone the window is read in
     * @param overrides override intervals; {@code open} is {@code mode=on}, false is
     *                  {@code mode=off}
     * @param now       the instant to answer for
     * @param limit     at most this many transitions
     */
    public static Evaluation evaluate(String daysSpec, LocalTime from, LocalTime to, ZoneId zone,
                                      List<Interval> overrides, ZonedDateTime now, int limit) {
        boolean configured = daysSpec != null;
        Spans spans = spansOf(daysSpec, from, to, zone, overrides,
                now.toLocalDate().minusDays(1), now.toLocalDate().plusDays(HORIZON_DAYS));
        List<Interval> open = spans.open();
        List<Interval> closed = spans.closed();

        // Every instant at which the answer could change, after `now` and inside the
        // horizon. The horizon bound is what keeps the always-open span above from
        // reporting a "close" at the end of time.
        Instant horizonEnd = now.plusDays(HORIZON_DAYS).toInstant();
        TreeSet<Instant> boundaries = new TreeSet<>();
        for (Interval interval : open) {
            addBoundary(boundaries, interval.from(), now.toInstant(), horizonEnd);
            addBoundary(boundaries, interval.to(), now.toInstant(), horizonEnd);
        }
        for (Interval interval : closed) {
            addBoundary(boundaries, interval.from(), now.toInstant(), horizonEnd);
            addBoundary(boundaries, interval.to(), now.toInstant(), horizonEnd);
        }

        boolean inWindow = effective(now.toInstant(), open, closed);
        List<Transition> transitions = new ArrayList<>();
        boolean current = inWindow;
        for (Instant boundary : boundaries) {
            boolean after = effective(boundary, open, closed);
            if (after == current) {
                continue;
            }
            transitions.add(new Transition(boundary, after ? KIND_OPEN : KIND_CLOSE,
                    sourceAt(boundary, overrides), noteAt(boundary, overrides)));
            current = after;
            if (transitions.size() >= limit) {
                break;
            }
        }

        Interval active = newestCovering(now.toInstant(), overrides);
        String reason = active != null ? REASON_OVERRIDE
                : (configured ? REASON_SCHEDULE : REASON_NOT_CONFIGURED);
        // The card's four-word dictionary, in the order that decides it: an override that
        // covers this instant names the state, because it is the instruction an operator
        // gave most recently. Only when nothing overrides does the recurring window get
        // to name it — and then the down case is `scheduled_off`, a plan's verdict. It is
        // not `offline`: nothing here measured the host, and this class has no word for
        // a measurement.
        String state;
        if (active != null) {
            state = active.open() ? STATE_OVERRIDE_ON : STATE_OVERRIDE_OFF;
        } else {
            state = inWindow ? STATE_AVAILABLE : STATE_SCHEDULED_OFF;
        }
        // `scheduledOff` stays the plain window verdict, additive to the dictionary: the
        // booleans answer "what does the window say", `state` answers "what is in force".
        boolean scheduledOff = !inWindow;
        return new Evaluation(configured, inWindow, state, scheduledOff, reason, active,
                transitions);
    }

    /**
     * The open and closed spans that decide the effective availability of a subject,
     * expanded over the days {@code first..last}.
     *
     * <p>Extracted from {@link #evaluate} when MR2 needed the same expansion for a
     * different question — "which flips fall inside this interval" instead of "what
     * follows this instant". Two copies of the day expansion would mean two DST
     * behaviours to test, which is the one thing this class exists to avoid.
     */
    private static Spans spansOf(String daysSpec, LocalTime from, LocalTime to, ZoneId zone,
                                 List<Interval> overrides, LocalDate first, LocalDate last) {
        List<Interval> open = new ArrayList<>();
        List<Interval> closed = new ArrayList<>();

        if (daysSpec == null) {
            // No schedule is not "never available". Every subject was available around
            // the clock before this story existed, and a schedule is an added constraint,
            // not a precondition — so the base state is one open span and an override is
            // the only thing that can interrupt it.
            open.add(new Interval(Instant.MIN, Instant.MAX, true, SOURCE_SCHEDULE, null, null));
        } else {
            Set<DayOfWeek> days = parseDays(daysSpec);
            for (LocalDate date = first; !date.isAfter(last); date = date.plusDays(1)) {
                if (!days.contains(date.getDayOfWeek())) {
                    continue;
                }
                // ZonedDateTime.of is the whole DST story: it resolves this wall-clock
                // reading to a real instant, whatever the offset on that day is.
                ZonedDateTime opens = ZonedDateTime.of(date, from, zone);
                ZonedDateTime closes = ZonedDateTime.of(date, to, zone);
                if (!closes.isAfter(opens)) {
                    // 22:00-06:00 is a night shift, not a mistake: the close belongs to
                    // the next day.
                    closes = closes.plusDays(1);
                }
                open.add(new Interval(opens.toInstant(), closes.toInstant(), true,
                        SOURCE_SCHEDULE, null, null));
            }
        }

        for (Interval override : overrides) {
            if (override.open()) {
                open.add(override);
            } else {
                closed.add(override);
            }
        }
        return new Spans(open, closed);
    }

    /** The two lists of spans that the effective-availability set expression reads. */
    private record Spans(List<Interval> open, List<Interval> closed) {
    }

    /**
     * Every flip of the effective availability whose instant lies inside the closed
     * interval {@code [windowStart, windowEnd]} — the question
     * {@code GET /api/v1/resources/due-actions} asks.
     *
     * <p>{@link #evaluate} cannot answer it. That method walks the future of one instant
     * and deliberately drops a boundary that is not strictly after it, because "what
     * changes next" has no use for a flip that already happened. An adapter polling for
     * actions to run needs the opposite: a boundary a few minutes in the past is exactly
     * the thing it missed between two polls, and a boundary a few minutes ahead is the
     * one it should be preparing. So this method takes an interval, not an instant, and
     * its bounds are inclusive.
     *
     * <p>The day expansion is anchored on the interval itself rather than on a horizon,
     * which is what makes the answer independent of how far ahead the caller is looking:
     * a four-minute window needs the days around it, and nothing else.
     *
     * @param windowStart inclusive lower bound of the interval
     * @param windowEnd   inclusive upper bound; earlier than {@code windowStart} → empty
     * @param limit       at most this many flips
     */
    public static List<Transition> boundariesWithin(String daysSpec, LocalTime from, LocalTime to,
                                                    ZoneId zone, List<Interval> overrides,
                                                    Instant windowStart, Instant windowEnd,
                                                    int limit) {
        if (windowStart == null || windowEnd == null) {
            throw new BadRequestException("windowStart and windowEnd are required — the question "
                    + "is which flips fall between two instants, and both have to be named",
                    "windowStart");
        }
        if (windowEnd.isBefore(windowStart)) {
            return List.of();
        }
        Spans spans = spansOf(daysSpec, from, to, zone, overrides,
                LocalDate.ofInstant(windowStart, zone).minusDays(1),
                LocalDate.ofInstant(windowEnd, zone).plusDays(1));

        TreeSet<Instant> boundaries = new TreeSet<>();
        for (Interval interval : spans.open()) {
            addWindowBoundary(boundaries, interval.from(), windowStart, windowEnd);
            addWindowBoundary(boundaries, interval.to(), windowStart, windowEnd);
        }
        for (Interval interval : spans.closed()) {
            addWindowBoundary(boundaries, interval.from(), windowStart, windowEnd);
            addWindowBoundary(boundaries, interval.to(), windowStart, windowEnd);
        }

        List<Transition> flips = new ArrayList<>();
        for (Instant boundary : boundaries) {
            // The kind of a flip is what the state becomes, and a half-open interval
            // already says that: effective(boundary) is the state at and after it. The
            // instant before is the state it replaced — a boundary that changes nothing
            // (two rules ending where another begins) is not a flip and is not reported.
            boolean after = effective(boundary, spans.open(), spans.closed());
            boolean before = effective(boundary.minusNanos(1), spans.open(), spans.closed());
            if (after == before) {
                continue;
            }
            flips.add(new Transition(boundary, after ? KIND_OPEN : KIND_CLOSE,
                    sourceAt(boundary, overrides), noteAt(boundary, overrides)));
            if (flips.size() >= limit) {
                break;
            }
        }
        return flips;
    }

    /**
     * Collect a boundary that falls inside a closed interval. The always-open span of an
     * unconfigured subject sits at {@link Instant#MIN} and {@link Instant#MAX}; both are
     * outside any interval a caller can name, which is why "no schedule" contributes no
     * flip here instead of contributing the end of the world.
     */
    private static void addWindowBoundary(TreeSet<Instant> boundaries, Instant at,
                                          Instant windowStart, Instant windowEnd) {
        if (!at.isBefore(windowStart) && !at.isAfter(windowEnd)) {
            boundaries.add(at);
        }
    }

    private static void addBoundary(TreeSet<Instant> boundaries, Instant at, Instant now,
                                    Instant horizonEnd) {
        if (at.isAfter(now) && !at.isAfter(horizonEnd)) {
            boundaries.add(at);
        }
    }

    /** Inside some open interval and not inside any closed one — half-open intervals. */
    private static boolean effective(Instant at, List<Interval> open, List<Interval> closed) {
        for (Interval interval : closed) {
            if (interval.covers(at)) {
                return false;
            }
        }
        for (Interval interval : open) {
            if (interval.covers(at)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Which rule has a boundary at this instant. An override edge wins the attribution:
     * if a flip happens exactly where an override starts or ends, the override is why.
     */
    private static String sourceAt(Instant at, List<Interval> overrides) {
        for (Interval override : overrides) {
            if (override.from().equals(at) || override.to().equals(at)) {
                return SOURCE_OVERRIDE;
            }
        }
        return SOURCE_SCHEDULE;
    }

    private static String noteAt(Instant at, List<Interval> overrides) {
        for (Interval override : overrides) {
            if (override.from().equals(at) || override.to().equals(at)) {
                return override.note();
            }
        }
        return null;
    }

    /** The newest override covering {@code at} — "the instruction that stands". */
    private static Interval newestCovering(Instant at, List<Interval> overrides) {
        Interval newest = null;
        for (Interval override : overrides) {
            if (!override.covers(at)) {
                continue;
            }
            if (newest == null || idOf(override) >= idOf(newest)) {
                newest = override;
            }
        }
        return newest;
    }

    private static long idOf(Interval interval) {
        return interval.overrideId() == null ? 0L : interval.overrideId();
    }

    /** Day names accepted by {@link #parseDays}, for error messages and docs. */
    public static List<String> dayNames() {
        return Arrays.asList("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun");
    }
}
