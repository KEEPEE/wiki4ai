package com.wiki4ai.service;

import com.wiki4ai.dto.ActorAvailabilityDTO;
import com.wiki4ai.dto.ActorAvailabilityRequestDTO;
import com.wiki4ai.dto.ActorOverrideDTO;
import com.wiki4ai.dto.ActorOverrideRequestDTO;
import com.wiki4ai.dto.ActorScheduleDTO;
import com.wiki4ai.dto.ActorTransitionDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ActorAvailability;
import com.wiki4ai.model.ActorOverride;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorAvailabilityRepository;
import com.wiki4ai.repository.ActorOverrideRepository;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.wiki4ai.service.ResourceScheduleCalculator.Evaluation;
import com.wiki4ai.service.ResourceScheduleCalculator.Interval;
import com.wiki4ai.service.ResourceScheduleCalculator.Transition;

/**
 * Availability of an actor (WIKI4AI-251 MR2): the recurring window, its temporary
 * exceptions, and the computed future — the actor half of what
 * {@code ResourceAvailabilityService} does for a resource, answered by the same
 * calculator.
 *
 * <h2>Why this exists at all</h2>
 * MR1 answered "when is this resource meant to be up". MR2's planning gate cannot be
 * stated without the same answer about an agent: a claim is per-actor, so the window that
 * decides whether the work can outlive its lease is the actor's. This service is where
 * that window is written and read; {@link WindowClosingService} is where it refuses a
 * claim, and {@code ActorInboxService} is where it warns before it happens.
 *
 * <h2>It is not presence, and it is not a timesheet</h2>
 * {@code Actor.lastSeenAt} / {@code presenceStatus} (WIKI4AI-224) measure whether an
 * agent answers now. This row is a statement of intent about which hours an agent works.
 * An agent can be present outside its window and absent inside it; both readings are
 * correct at once and neither is derived from the other. Nothing here reports that an
 * agent was ever seen, and nothing here may be used to say so.
 *
 * <h2>Access rule — the actor rule, not the resource rule</h2>
 * <ul>
 *   <li><b>read</b> → any authenticated caller. A schedule is operational information
 *       about a thing the whole coordination reads; the gate and the inbox both act on it
 *       for callers who did not write it.</li>
 *   <li><b>write</b> → the actor's owner, an ADMIN user, or a token with the
 *       {@code admin} scope. This is {@code ActorService.checkOwnership}, the rule that
 *       already decides who may change an actor; a schedule is a change to the actor, so
 *       it is decided by the same authority. It is deliberately <em>not</em> the resource
 *       rule (ADMIN only): an agent that works nights should be able to say so about
 *       itself.</li>
 * </ul>
 *
 * <h2>The arithmetic is not duplicated</h2>
 * Every computation here calls {@link ResourceScheduleCalculator}. Its signatures take
 * days, times, a zone and intervals — no resource, no id, no repository — which is what
 * lets a second subject be added without a second arithmetic and without a second set of
 * tests for midnight windows, DST changeovers and override precedence.
 */
@Slf4j
@Service
@Transactional(readOnly = true)
public class ActorAvailabilityService {

    /** Upper bound on the free-text reason of an override (the VARCHAR(255) of V45). */
    private static final int MAX_NOTE_LENGTH = 255;

    private final ActorRepository actorRepository;
    private final ActorAvailabilityRepository availabilityRepository;
    private final ActorOverrideRepository overrideRepository;
    private final UserRepository userRepository;
    private final RequestActorResolver requestActorResolver;
    private final EffectiveAdmin effectiveAdmin;

    /** The clock every "now" here comes from ({@code ClockConfig}). */
    private final Clock clock;

    public ActorAvailabilityService(ActorRepository actorRepository,
                                    ActorAvailabilityRepository availabilityRepository,
                                    ActorOverrideRepository overrideRepository,
                                    UserRepository userRepository,
                                    RequestActorResolver requestActorResolver,
                                    EffectiveAdmin effectiveAdmin,
                                    Clock clock) {
        this.actorRepository = actorRepository;
        this.availabilityRepository = availabilityRepository;
        this.overrideRepository = overrideRepository;
        this.userRepository = userRepository;
        this.requestActorResolver = requestActorResolver;
        this.effectiveAdmin = effectiveAdmin;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    // ── Availability ──────────────────────────────────────────────────────────

    /**
     * The schedule of one actor. Unknown id → 404. No schedule → 200 with
     * {@code configured=false}: "not configured" is the state every actor is in until
     * somebody writes one, and a 404 would make it indistinguishable from "no such
     * actor". It does not mean "never available" — it means around the clock, and the
     * claim gate does not fire for such an actor.
     */
    public ActorAvailabilityDTO get(Long actorId) {
        Actor actor = requireActor(actorId);
        return availabilityRepository.findByActorId(actor.getId())
                .map(availability -> toDTO(availability, actor))
                .orElseGet(() -> ActorAvailabilityDTO.builder()
                        .actorId(actor.getId())
                        .actorHandle(actor.getHandle())
                        .configured(false)
                        .build());
    }

    /** Replace the schedule of one actor (PUT is a whole replacement, not a patch). */
    @Transactional
    public ActorAvailabilityDTO set(Long actorId, ActorAvailabilityRequestDTO request,
                                    String username) {
        Actor actor = requireWritableActor(actorId, username, "set the schedule of");
        if (request == null) {
            throw new BadRequestException("Request body is required");
        }

        String days = ResourceScheduleCalculator.normalizeDays(request.getDays());
        LocalTime from = ResourceScheduleCalculator.parseTime(request.getFrom(), "from");
        LocalTime to = ResourceScheduleCalculator.parseTime(request.getTo(), "to");
        ZoneId zone = ResourceScheduleCalculator.parseZone(request.getTz());
        if (from.equals(to)) {
            // `to` before `from` is a night shift; `to` equal to `from` is neither a
            // window nor a wrap, so it is the one spelling that is refused.
            throw new BadRequestException("from and to must differ — '"
                    + ResourceScheduleCalculator.canonicalTime(from) + "' to itself is "
                    + "neither a window nor a window that crosses midnight", "to");
        }

        ActorAvailability availability = availabilityRepository.findByActorId(actor.getId())
                .orElseGet(() -> ActorAvailability.builder().actorId(actor.getId()).build());
        availability.setDays(days);
        availability.setFromTime(from);
        availability.setToTime(to);
        availability.setTz(zone.getId());
        ActorAvailability saved = availabilityRepository.save(availability);
        log.info("Actor {} availability set to {} {}-{} {}", actor.getId(), days,
                ResourceScheduleCalculator.canonicalTime(from),
                ResourceScheduleCalculator.canonicalTime(to), zone.getId());
        return toDTO(saved, actor);
    }

    // ── Overrides ─────────────────────────────────────────────────────────────

    /**
     * Add a temporary exception to an actor's window. The direction ({@code mode}) is
     * required and has no default: "off, this agent is away" is half of what an exception
     * means, and a default would turn a forgotten direction into an "on".
     */
    @Transactional
    public ActorOverrideDTO addOverride(Long actorId, ActorOverrideRequestDTO request,
                                        String username) {
        Actor actor = requireWritableActor(actorId, username, "add an override to");
        if (request == null) {
            throw new BadRequestException("Request body is required");
        }

        ActorAvailability availability = availabilityRepository.findByActorId(actor.getId())
                .orElse(null);
        ZoneId fallback = availability == null
                ? ZoneId.of(ActorAvailability.DEFAULT_TZ)
                : ZoneId.of(availability.zoneId());

        String mode = requireMode(request.getMode());
        Instant to = ResourceScheduleCalculator.parseInstant(
                requireEnd(request), fallback, "to");
        Instant from = request.getFrom() == null || request.getFrom().isBlank()
                ? clock.instant()
                : ResourceScheduleCalculator.parseInstant(request.getFrom(), fallback, "from");
        if (!to.isAfter(from)) {
            throw new BadRequestException("to '"
                    + ResourceScheduleCalculator.toUtcLocal(to)
                    + "' must be later than from '" + ResourceScheduleCalculator.toUtcLocal(from)
                    + "' — an override that ends before it starts applies to nothing", "to");
        }
        String note = requireNote(request.getNote());

        ActorOverride saved = overrideRepository.save(ActorOverride.builder()
                .actorId(actor.getId())
                .fromAt(ResourceScheduleCalculator.toUtcLocal(from))
                .toAt(ResourceScheduleCalculator.toUtcLocal(to))
                .mode(mode)
                .state(ActorOverride.STATE_OPEN)
                .note(note)
                .build());
        log.info("Actor {} override {} from {} to {}", actor.getId(), mode,
                saved.getFromAt(), saved.getToAt());
        return toOverrideDTO(saved, actor, clock.instant());
    }

    // ── The computed future ───────────────────────────────────────────────────

    /**
     * The effective state of one actor now, and the flips that follow.
     *
     * <p>The endpoint an agent reads to see the claim gate coming: the same
     * {@code wiki4ai.availability.window-closing-minutes} threshold that turns a
     * {@code close} transition into a 409 {@code WINDOW_CLOSING} is visible here as that
     * transition, before it becomes a refusal.
     */
    public ActorScheduleDTO schedule(Long actorId, Integer transitions) {
        Actor actor = requireActor(actorId);
        int limit = requireLimit(transitions);
        ZonedDateTime now = ZonedDateTime.now(clock);

        ActorAvailability availability = availabilityRepository.findByActorId(actor.getId())
                .orElse(null);
        ZoneId zone = availability == null
                ? ZoneId.of(ActorAvailability.DEFAULT_TZ)
                : ZoneId.of(availability.zoneId());

        LocalDateTime horizonFrom = ResourceScheduleCalculator.toUtcLocal(now.toInstant());
        List<ActorOverride> rows = overrideRepository
                .findByActorIdAndToAtAfterOrderByFromAtAsc(actor.getId(), horizonFrom);
        List<Interval> intervals = new ArrayList<>();
        Map<Long, ActorOverride> rowsById = new HashMap<>();
        for (ActorOverride row : rows) {
            intervals.add(toInterval(row));
            rowsById.put(row.getId(), row);
        }

        Evaluation evaluation = ResourceScheduleCalculator.evaluate(
                availability == null ? null : availability.getDays(),
                availability == null ? null : availability.getFromTime(),
                availability == null ? null : availability.getToTime(),
                zone, intervals, now, limit);

        List<ActorTransitionDTO> transitions1 = new ArrayList<>();
        for (Transition transition : evaluation.transitions()) {
            transitions1.add(ActorTransitionDTO.builder()
                    .at(ResourceScheduleCalculator.toUtcLocal(transition.at()))
                    .kind(transition.kind())
                    .source(transition.source())
                    .atLocal(transition.at().atZone(zone).toString())
                    .note(transition.note())
                    .build());
        }

        ActorOverrideDTO active = null;
        if (evaluation.activeOverride() != null) {
            ActorOverride row = rowsById.get(evaluation.activeOverride().overrideId());
            active = row != null
                    ? toOverrideDTO(row, actor, now.toInstant())
                    : toOverrideDTO(evaluation.activeOverride(), actor);
        }

        return ActorScheduleDTO.builder()
                .actorId(actor.getId())
                .actorHandle(actor.getHandle())
                .configured(evaluation.configured())
                .days(availability == null ? null : availability.getDays())
                .from(availability == null ? null
                        : ResourceScheduleCalculator.canonicalTime(availability.getFromTime()))
                .to(availability == null ? null
                        : ResourceScheduleCalculator.canonicalTime(availability.getToTime()))
                .tz(availability == null ? null : availability.zoneId())
                .at(ResourceScheduleCalculator.toUtcLocal(now.toInstant()))
                .state(evaluation.state())
                .inWindow(evaluation.inWindow())
                .scheduledOff(evaluation.scheduledOff())
                .reason(evaluation.reason())
                .activeOverride(active)
                .transitions(transitions1)
                .build();
    }

    // ── Validation of the request vocabulary ──────────────────────────────────

    private String requireMode(String mode) {
        if (mode == null || mode.isBlank()) {
            throw new BadRequestException("mode is required — 'on' makes the actor available "
                    + "for the window, 'off' takes that availability away; there is no default "
                    + "because a forgotten direction must not become an 'on'", "mode");
        }
        String normalized = mode.trim().toLowerCase(java.util.Locale.ROOT);
        if (!ActorOverride.MODE_ON.equals(normalized)
                && !ActorOverride.MODE_OFF.equals(normalized)) {
            throw new BadRequestException("Unknown mode '" + mode + "' — expected 'on' "
                    + "(available for the window) or 'off' (not available)", "mode");
        }
        return normalized;
    }

    /** {@code to} or its alias {@code until}; both with different values → 400. */
    private String requireEnd(ActorOverrideRequestDTO request) {
        String to = request.getTo();
        String until = request.getUntil();
        boolean hasTo = to != null && !to.isBlank();
        boolean hasUntil = until != null && !until.isBlank();
        if (hasTo && hasUntil && !to.trim().equals(until.trim())) {
            throw new BadRequestException("to '" + to + "' and until '" + until
                    + "' disagree — they are the same field, and one window has one end", "to");
        }
        return hasTo ? to.trim() : (hasUntil ? until.trim() : null);
    }

    private String requireNote(String note) {
        if (note == null) {
            return null;
        }
        String trimmed = note.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_NOTE_LENGTH) {
            throw new BadRequestException("note must be at most " + MAX_NOTE_LENGTH
                    + " characters (got " + trimmed.length() + ")", "note");
        }
        return trimmed;
    }

    private int requireLimit(Integer transitions) {
        if (transitions == null) {
            return ResourceScheduleCalculator.DEFAULT_TRANSITIONS;
        }
        if (transitions < 1 || transitions > ResourceScheduleCalculator.MAX_TRANSITIONS) {
            throw new BadRequestException("transitions must be between 1 and "
                    + ResourceScheduleCalculator.MAX_TRANSITIONS + " (got " + transitions + ")",
                    "transitions");
        }
        return transitions;
    }

    // ── Lookups and access ────────────────────────────────────────────────────

    private Actor requireActor(Long actorId) {
        if (actorId == null) {
            throw new EntityNotFoundException("Actor not found with id: " + actorId);
        }
        return actorRepository.findById(actorId)
                .orElseThrow(() -> new EntityNotFoundException("Actor not found with id: "
                        + actorId));
    }

    /**
     * The ownership rule of {@code ActorService.checkOwnership}, reached through the
     * helper that story exposed for exactly this: the actor's owner, or an ADMIN whose
     * credential may carry the role (WIKI4AI-141), or a token carrying the {@code admin}
     * scope. An unowned (system) actor can only be
     * written by an ADMIN — a schedule for an actor nobody owns is an administrative
     * statement about it.
     */
    private Actor requireWritableActor(Long actorId, String username, String action) {
        Actor actor = requireActor(actorId);
        User user = resolveUser(username);
        if (effectiveAdmin.mayActAsAdmin(user)) {
            return actor;
        }
        if (user != null && user.getId() != null && user.getId().equals(actor.getOwnerUserId())) {
            return actor;
        }
        if (requestActorResolver.currentIdentity().scopes()
                .contains(ApiTokenService.SCOPE_ADMIN)) {
            return actor;
        }
        throw new AccessDeniedException("You can only " + action + " actors that you own, as an "
                + "ADMIN user or with a token that carries the '"
                + ApiTokenService.SCOPE_ADMIN + "' scope");
    }

    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    // ── DTO conversion (manual — no MapStruct, SPEC rule 13) ──────────────────

    private ActorAvailabilityDTO toDTO(ActorAvailability availability, Actor actor) {
        return ActorAvailabilityDTO.builder()
                .actorId(availability.getActorId())
                .actorHandle(actor.getHandle())
                .configured(true)
                .days(availability.getDays())
                .from(ResourceScheduleCalculator.canonicalTime(availability.getFromTime()))
                .to(ResourceScheduleCalculator.canonicalTime(availability.getToTime()))
                .tz(availability.zoneId())
                .createdAt(availability.getCreatedAt())
                .updatedAt(availability.getUpdatedAt())
                .build();
    }

    private Interval toInterval(ActorOverride override) {
        return new Interval(
                override.getFromAt().toInstant(ZoneOffset.UTC),
                override.getToAt().toInstant(ZoneOffset.UTC),
                override.isOn(),
                ResourceScheduleCalculator.SOURCE_OVERRIDE,
                override.getNote(),
                override.getId());
    }

    private ActorOverrideDTO toOverrideDTO(ActorOverride override, Actor actor, Instant now) {
        return ActorOverrideDTO.builder()
                .id(override.getId())
                .actorId(override.getActorId())
                .actorHandle(actor.getHandle())
                .fromAt(override.getFromAt())
                .toAt(override.getToAt())
                .mode(override.getMode())
                .status(override.getState())
                .note(override.getNote())
                .active(override.covers(ResourceScheduleCalculator.toUtcLocal(now)))
                .createdAt(override.getCreatedAt())
                .build();
    }

    /**
     * Fallback view of the active override, rebuilt from the calculator's record. The
     * record knows the direction and nothing else, so only {@code mode} is filled: the
     * activity flag and the timestamp belong to the row, and inventing them here would put
     * a value in the response that no stored row has.
     */
    private ActorOverrideDTO toOverrideDTO(Interval interval, Actor actor) {
        return ActorOverrideDTO.builder()
                .id(interval.overrideId())
                .actorId(actor.getId())
                .actorHandle(actor.getHandle())
                .fromAt(ResourceScheduleCalculator.toUtcLocal(interval.from()))
                .toAt(ResourceScheduleCalculator.toUtcLocal(interval.to()))
                .mode(interval.open() ? ActorOverride.MODE_ON : ActorOverride.MODE_OFF)
                .note(interval.note())
                .active(true)
                .build();
    }
}
