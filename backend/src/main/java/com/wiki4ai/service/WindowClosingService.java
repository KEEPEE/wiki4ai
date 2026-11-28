package com.wiki4ai.service;

import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ActorAvailability;
import com.wiki4ai.model.ActorOverride;
import com.wiki4ai.model.Reservation;
import com.wiki4ai.model.Resource;
import com.wiki4ai.model.ResourceAvailability;
import com.wiki4ai.model.ResourceOverride;
import com.wiki4ai.repository.ActorAvailabilityRepository;
import com.wiki4ai.util.Times;
import com.wiki4ai.repository.ActorOverrideRepository;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ReservationRepository;
import com.wiki4ai.repository.ResourceAvailabilityRepository;
import com.wiki4ai.repository.ResourceOverrideRepository;
import com.wiki4ai.repository.ResourceRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.wiki4ai.service.ResourceScheduleCalculator.Evaluation;
import com.wiki4ai.service.ResourceScheduleCalculator.Interval;
import com.wiki4ai.service.ResourceScheduleCalculator.Transition;

/**
 * The planning gate of WIKI4AI-251 MR2: refuse to start work that cannot outlive the
 * window it starts inside, and say so with a code a machine can branch on.
 *
 * <h2>The failure this prevents</h2>
 * A claim grants a 45-minute lease. A window that closes in twelve minutes does not: the
 * work is still {@code claimed} when the agent that took it is gone, and the reaper takes
 * it back later, with the effort of the first claimant wasted and the item's history
 * carrying a lease that was never finishable. The gate is one comparison at the door that
 * already decides who works — {@code claim} — and it is cheap because the arithmetic it
 * needs is the one MR1 already computes.
 *
 * <h2>Two windows are in play, and both are checked</h2>
 * <ul>
 *   <li><b>the actor's</b> — a claim is per-actor, so the agent's own schedule is the
 *       first thing to ask about. It comes from {@code actor_availability} +
 *       {@code actor_overrides} (V45) through the same calculator MR1 built for
 *       resources.</li>
 *   <li><b>the resource's</b> — a work item is bound to a resource through a live
 *       reservation ({@code reservations.work_item_id}, V25). Work that holds a machine
 *       cannot outlast the machine's window either, so every resource the item is still
 *       holding is asked the same question.</li>
 * </ul>
 *
 * <h2>No schedule is not a closed door</h2>
 * A subject with no availability row is available around the clock — the state every
 * resource and every actor was in before this story existed, and the reason the gate does
 * not fire for them. The gate refuses only a window that is <em>closing</em>; it never
 * refuses a window that is merely not open, because "who may start work while nothing is
 * scheduled" is not this card's question and refusing it would lock out every actor who
 * never wrote a schedule.
 *
 * <h2>The threshold is configured, and the refusal is machine-readable</h2>
 * {@code wiki4ai.availability.window-closing-minutes} (default
 * {@value #DEFAULT_WINDOW_CLOSING_MINUTES}) is read like every other threshold here, and
 * the 409 message begins with {@link #WINDOW_CLOSING_TOKEN} for the same reason
 * {@code WorkItemService.CLAIM_GRACE_TOKEN} does: a client must be able to branch on the
 * reason without pattern-matching a sentence.
 */
@Slf4j
@Service
@Transactional(readOnly = true)
public class WindowClosingService {

    /** The card's default: refuse a claim with less than this many minutes of window left. */
    public static final int DEFAULT_WINDOW_CLOSING_MINUTES = 15;

    /**
     * The machine-readable prefix of the 409 this gate produces. Same role as
     * {@code WorkItemService.RESULT_COMMENT_REQUIRED} and {@code CLAIM_GRACE_TOKEN}: the
     * token is the part a client branches on, the sentence after it is the part a human
     * acts on.
     */
    public static final String WINDOW_CLOSING_TOKEN = "WINDOW_CLOSING";

    /**
     * Threshold in minutes, from {@code wiki4ai.availability.window-closing-minutes}.
     * Field injection with an initializer, exactly like {@code WorkItemService}'s lease
     * settings: Spring overwrites the field after construction, and a service assembled by
     * hand keeps the initializer instead of a zero that would refuse every claim.
     */
    @Value("${wiki4ai.availability.window-closing-minutes:15}")
    private int windowClosingMinutes = DEFAULT_WINDOW_CLOSING_MINUTES;

    private final ActorRepository actorRepository;
    private final ActorAvailabilityRepository actorAvailabilityRepository;
    private final ActorOverrideRepository actorOverrideRepository;
    private final ResourceRepository resourceRepository;
    private final ResourceAvailabilityRepository resourceAvailabilityRepository;
    private final ResourceOverrideRepository resourceOverrideRepository;
    private final ReservationRepository reservationRepository;

    /** The clock every "now" here comes from ({@code ClockConfig}). */
    private final Clock clock;

    public WindowClosingService(ActorRepository actorRepository,
                                ActorAvailabilityRepository actorAvailabilityRepository,
                                ActorOverrideRepository actorOverrideRepository,
                                ResourceRepository resourceRepository,
                                ResourceAvailabilityRepository resourceAvailabilityRepository,
                                ResourceOverrideRepository resourceOverrideRepository,
                                ReservationRepository reservationRepository,
                                Clock clock) {
        this.actorRepository = actorRepository;
        this.actorAvailabilityRepository = actorAvailabilityRepository;
        this.actorOverrideRepository = actorOverrideRepository;
        this.resourceRepository = resourceRepository;
        this.resourceAvailabilityRepository = resourceAvailabilityRepository;
        this.resourceOverrideRepository = resourceOverrideRepository;
        this.reservationRepository = reservationRepository;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    /** The configured threshold, in minutes. Read by the inbox stream and by tests. */
    public int getWindowClosingMinutes() {
        return windowClosingMinutes;
    }

    /**
     * A window that closes inside the threshold, with the "now" it was measured from.
     *
     * <p>The pair travels together because the useful half of the answer is "how long
     * is left", and a caller that re-reads the clock to compute it gets a different
     * number than the one this service compared against the threshold — usually by
     * milliseconds, occasionally by exactly the boundary a test is trying to pin.
     */
    public record Closing(Instant at, Instant now) {

        /** Whole minutes left, rounded to the nearest — the number a human reads. */
        public long minutesLeft() {
            return Math.round((at.getEpochSecond() - now.getEpochSecond()) / 60.0);
        }
    }

    /**
     * The actor's window, if it closes inside the threshold. Empty means "nothing to warn
     * about": no schedule, a window that does not close, or a close far enough away that
     * the claim after it is still finishable.
     *
     * <p>This is the question the {@code window_closing} inbox stream asks and the claim
     * gate asks, in one place on purpose. A warning computed by a second arithmetic would
     * drift from the refusal it is supposed to precede, and the drift would be invisible
     * until an agent was refused without ever having been told.
     */
    public Optional<Closing> actorClosingSoon(Long actorId) {
        if (windowClosingMinutes <= 0) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        return nextActorClose(actorId, now)
                .filter(at -> !at.isAfter(now.plusSeconds(windowClosingMinutes * 60L)))
                .map(at -> new Closing(at, now));
    }

    // ── The gate ──────────────────────────────────────────────────────────────

    /**
     * Refuse a claim whose window closes inside the threshold.
     *
     * <p>Called from {@code WorkItemService.claimWorkItem} before the conditional UPDATE,
     * like the reap grace and the dependency gate before it: it adds a reason to lose the
     * claim, it does not decide the race. Two callers that both pass this check still
     * have exactly one of them win the {@code UPDATE ... WHERE status='ready'}.
     *
     * <p>A threshold of zero or less switches the gate off — the configuration is the
     * operator's, and "never refuse on account of a window" is a legitimate setting for a
     * deployment whose actors have no schedules at all.
     *
     * @throws IllegalArgumentException the actor's window, or that of a resource the item
     *                                  is holding, closes inside the threshold;
     *                                  {@code GlobalExceptionHandler} maps it to 409
     */
    public void requireWindowOpenForClaim(Long workItemId, Long actorId) {
        if (windowClosingMinutes <= 0) {
            return;
        }
        Instant now = clock.instant();
        Instant deadline = now.plusSeconds(windowClosingMinutes * 60L);

        Optional<Closing> actorClosing = actorClosingSoon(actorId);
        if (actorClosing.isPresent()) {
            Closing closing = actorClosing.get();
            String handle = actorRepository.findById(actorId)
                    .map(Actor::getHandle)
                    .orElse("actor " + actorId);
            throw new IllegalArgumentException(WINDOW_CLOSING_TOKEN + ": work item " + workItemId
                    + " cannot be claimed — " + describe(closing)
                    + " of actor '" + handle + "' closes first. Extend it with "
                    + "POST /api/v1/actors/" + actorId + "/override, or claim when the window "
                    + "reopens.");
        }

        // The binding constraint, not the first row the repository happened to return. An
        // item can hold two resources whose windows shut at different minutes; a message
        // naming the later one sends the caller to extend the wrong window while the
        // earlier one is what actually blocks the claim.
        Optional<Binding> binding = earliestResourceBindingSoon(workItemId, now, deadline);
        if (binding.isEmpty()) {
            return;
        }
        Binding holding = binding.get();
        throw new IllegalArgumentException(WINDOW_CLOSING_TOKEN + ": work item " + workItemId
                + " cannot be claimed — " + describe(holding.closing())
                + " of resource '" + holding.resourceKey() + "', which this item is holding "
                + "(reservation " + holding.reservationId() + "). Extend it with "
                + "POST /api/v1/resources/" + holding.resourceKey() + "/override, or release "
                + "the reservation first.");
    }

    /**
     * The same question the gate asks of the resources an item is holding, answered
     * instead of thrown — for a caller that has to warn rather than refuse.
     *
     * <p>{@code GET /projects/{id}/actors/me/next} is the call that decides whether to
     * claim. A caller that only ever sees the 409 learns the rule by being refused; this
     * method lets the queue say "the item you are about to take cannot be taken now,
     * because the box it is holding shuts in N minutes" before the attempt. Same
     * arithmetic, same threshold, same earliest-binding rule as the gate — a warning
     * computed differently from the refusal is a warning that can be wrong.
     */
    public Optional<Binding> resourceClosingSoonForWorkItem(Long workItemId) {
        if (windowClosingMinutes <= 0) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        return earliestResourceBindingSoon(workItemId, now,
                now.plusSeconds(windowClosingMinutes * 60L));
    }

    /** The earliest unreleased reservation whose resource window closes inside the net. */
    private Optional<Binding> earliestResourceBindingSoon(Long workItemId, Instant now,
                                                          Instant deadline) {
        Reservation binding = null;
        Instant bindingClose = null;
        for (Reservation holding : reservationRepository
                .findByWorkItemIdAndReleasedAtIsNull(workItemId)) {
            Optional<Instant> resourceClose = nextResourceClose(holding.getResourceId(), now);
            if (resourceClose.isEmpty() || resourceClose.get().isAfter(deadline)) {
                continue;
            }
            if (bindingClose == null || resourceClose.get().isBefore(bindingClose)) {
                bindingClose = resourceClose.get();
                binding = holding;
            }
        }
        if (binding == null) {
            return Optional.empty();
        }
        String key = resourceRepository.findById(binding.getResourceId())
                .map(Resource::getKey)
                .orElse("resource " + binding.getResourceId());
        return Optional.of(new Binding(binding.getResourceId(), key, binding.getId(),
                new Closing(bindingClose, now)));
    }

    /**
     * A resource window that is closing, together with the holding that ties it to an
     * item. The key and the reservation id are part of the answer because both are what
     * the caller has to name: the key is where the override goes, the reservation is
     * what has to be released instead.
     */
    public record Binding(Long resourceId, String resourceKey, Long reservationId,
                          Closing closing) {
    }

    // ── The arithmetic ────────────────────────────────────────────────────────

    /**
     * When the actor's effective window closes next, or empty when it never closes.
     *
     * <p>"Never closes" covers two cases that must not be conflated by a caller: no
     * schedule at all (available around the clock), and a schedule that is open now with
     * no close inside the computed horizon. Both answer empty, and both mean the gate has
     * nothing to refuse on.
     */
    public Optional<Instant> nextActorClose(Long actorId, Instant now) {
        Optional<ActorAvailability> schedule =
                actorAvailabilityRepository.findByActorId(actorId);
        if (schedule.isEmpty()) {
            return Optional.empty();
        }
        ActorAvailability availability = schedule.get();
        List<Interval> overrides = new ArrayList<>();
        for (ActorOverride override : actorOverrideRepository
                .findByActorIdAndToAtAfterOrderByFromAtAsc(actorId,
                        ResourceScheduleCalculator.toUtcLocal(now))) {
            overrides.add(new Interval(
                    override.getFromAt().toInstant(java.time.ZoneOffset.UTC),
                    override.getToAt().toInstant(java.time.ZoneOffset.UTC),
                    override.isOn(),
                    ResourceScheduleCalculator.SOURCE_OVERRIDE,
                    override.getNote(),
                    override.getId()));
        }
        return firstClose(evaluate(availability.getDays(), availability.getFromTime(),
                availability.getToTime(), ZoneId.of(availability.zoneId()), overrides, now));
    }

    /** The same question of one resource. Empty when it has no schedule or never closes. */
    public Optional<Instant> nextResourceClose(Long resourceId, Instant now) {
        Optional<ResourceAvailability> schedule =
                resourceAvailabilityRepository.findByResourceId(resourceId);
        if (schedule.isEmpty()) {
            return Optional.empty();
        }
        ResourceAvailability availability = schedule.get();
        List<Interval> overrides = new ArrayList<>();
        for (ResourceOverride override : resourceOverrideRepository
                .findByResourceIdAndToAtAfterOrderByFromAtAsc(resourceId,
                        ResourceScheduleCalculator.toUtcLocal(now))) {
            overrides.add(new Interval(
                    override.getFromAt().toInstant(java.time.ZoneOffset.UTC),
                    override.getToAt().toInstant(java.time.ZoneOffset.UTC),
                    override.isOn(),
                    ResourceScheduleCalculator.SOURCE_OVERRIDE,
                    override.getNote(),
                    override.getId()));
        }
        return firstClose(evaluate(availability.getDays(), availability.getFromTime(),
                availability.getToTime(), ZoneId.of(availability.zoneId()), overrides, now));
    }

    private Evaluation evaluate(String days, java.time.LocalTime from, java.time.LocalTime to,
                                ZoneId zone, List<Interval> overrides, Instant now) {
        return ResourceScheduleCalculator.evaluate(days, from, to, zone, overrides,
                ZonedDateTime.ofInstant(now, zone),
                ResourceScheduleCalculator.MAX_TRANSITIONS);
    }

    /**
     * The first flip that ends availability. A subject that is outside its window right
     * now has its next {@code close} at the end of the NEXT window, which is far away —
     * and that is the correct answer for this gate, which refuses a closing window and
     * not an unopened one.
     */
    private Optional<Instant> firstClose(Evaluation evaluation) {
        return evaluation.transitions().stream()
                .filter(transition -> ResourceScheduleCalculator.KIND_CLOSE
                        .equals(transition.kind()))
                .map(Transition::at)
                .findFirst();
    }

    /** The sentence half of the refusal: how far away, and when, in both renderings. */
    private String describe(Closing closing) {
        long minutes = closing.minutesLeft();
        return "the window " + minutes + " minute" + (minutes == 1 ? "" : "s") + " from now ("
                + Times.utc(ResourceScheduleCalculator.toUtcLocal(closing.at()))
                + "), inside the "
                + windowClosingMinutes + " minute threshold (wiki4ai.availability."
                + "window-closing-minutes)";
    }
}
