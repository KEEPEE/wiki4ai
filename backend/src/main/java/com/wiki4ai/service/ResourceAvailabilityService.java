package com.wiki4ai.service;

import com.wiki4ai.dto.ResourceAvailabilityDTO;
import com.wiki4ai.dto.ResourceAvailabilityRequestDTO;
import com.wiki4ai.dto.ResourceOverrideDTO;
import com.wiki4ai.dto.ResourceOverrideRequestDTO;
import com.wiki4ai.dto.ResourceScheduleDTO;
import com.wiki4ai.dto.ResourceTransitionDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Resource;
import com.wiki4ai.model.ResourceAvailability;
import com.wiki4ai.model.ResourceOverride;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ResourceAvailabilityRepository;
import com.wiki4ai.repository.ResourceOverrideRepository;
import com.wiki4ai.repository.ResourceRepository;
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
 * Availability of a resource (WIKI4AI-251 MR1): the recurring window, its temporary
 * exceptions, and the computed future that falls out of both.
 *
 * <h2>Where the rules live</h2>
 * SPEC rule 7 again: validation, access and the meaning of a value are decided here. The
 * controller maps results to statuses; {@code GlobalExceptionHandler} turns
 * {@link BadRequestException} into a 400, {@link EntityNotFoundException} into a 404 and
 * {@link AccessDeniedException} into a 403. The arithmetic itself is in
 * {@link ResourceScheduleCalculator}, which is pure so it can be tested without a
 * database — the four behaviours the card names are unit tests, not integration tests.
 *
 * <h2>Access rule — the same rule {@code ResourceService} states</h2>
 * <ul>
 *   <li><b>read</b> availability and schedule → any authenticated caller. It is
 *       operational information about a global thing, exactly like reading the ledger.</li>
 *   <li><b>write</b> the schedule or add an override → an ADMIN user or a token carrying
 *       the {@code admin} scope. A schedule changes when capacity can be used, so it is
 *       the same authority that decides capacity, restated here rather than split across
 *       two services where it could drift.</li>
 * </ul>
 *
 * <h2>An exception states its direction: {@code mode}</h2>
 * {@code mode=on} makes the resource available for the override's window, {@code mode=off}
 * takes it away, and the direction overrides the recurring window in both directions. The
 * field is required on the way in — a default would turn a forgotten "off for maintenance"
 * into an "on", which is the wrong answer in the direction that matters. The row's
 * {@code status} ({@code open}/{@code closed}) is a different fact: whether the exception
 * is still a live row. It never decides availability, and the derivation here never reads
 * it.
 *
 * <h2>What MR1 does not do</h2>
 * Nothing is switched. No host is contacted, no agent is told to stop, no reservation is
 * refused because a window said so. The schedule is computed and reported; the derived
 * state is the card's dictionary — {@code available}, {@code scheduled_off},
 * {@code override_on}, {@code override_off} — and {@code scheduled_off} means "a plan
 * says this is down". It is deliberately not called {@code offline}, because nothing here
 * measured a host. MR2's adapter is the story that could act on this, and it is not this
 * MR.
 */
@Slf4j
@Service
@Transactional(readOnly = true)
public class ResourceAvailabilityService {

    /** Upper bound on the free-text reason of an override (the VARCHAR(255) of V43). */
    private static final int MAX_NOTE_LENGTH = 255;

    private final ResourceRepository resourceRepository;
    private final ResourceAvailabilityRepository availabilityRepository;
    private final ResourceOverrideRepository overrideRepository;
    private final UserRepository userRepository;
    private final RequestActorResolver requestActorResolver;
    private final EffectiveAdmin effectiveAdmin;

    /**
     * The clock every "now" in this service comes from ({@code ClockConfig}). Production
     * gets {@code Clock.systemDefaultZone()}, which is the same instant
     * {@code Instant.now()} and {@code ZonedDateTime.now(zone)} already read; a test
     * replaces one bean and stops depending on the hour the suite ran at.
     */
    private final Clock clock;

    public ResourceAvailabilityService(ResourceRepository resourceRepository,
                                       ResourceAvailabilityRepository availabilityRepository,
                                       ResourceOverrideRepository overrideRepository,
                                       UserRepository userRepository,
                                       RequestActorResolver requestActorResolver,
                                       EffectiveAdmin effectiveAdmin,
                                       Clock clock) {
        this.resourceRepository = resourceRepository;
        this.availabilityRepository = availabilityRepository;
        this.overrideRepository = overrideRepository;
        this.userRepository = userRepository;
        this.requestActorResolver = requestActorResolver;
        this.effectiveAdmin = effectiveAdmin;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    // ── Availability ──────────────────────────────────────────────────────────

    /**
     * The schedule of one resource. Unknown key → 404. No schedule → 200 with
     * {@code configured=false}: "not configured" is a state every resource is in until
     * somebody writes one, and answering 404 would make it indistinguishable from
     * "this resource does not exist".
     */
    public ResourceAvailabilityDTO get(String key) {
        Resource resource = requireResource(key);
        return availabilityRepository.findByResourceId(resource.getId())
                .map(availability -> toDTO(availability, resource.getKey()))
                .orElseGet(() -> ResourceAvailabilityDTO.builder()
                        .resourceId(resource.getId())
                        .resourceKey(resource.getKey())
                        .configured(false)
                        .build());
    }

    /**
     * Replace the schedule of one resource (PUT is a whole replacement, not a patch: a
     * schedule with a missing field is not a schedule, and half-updating one would leave
     * a window whose days and times disagree).
     */
    @Transactional
    public ResourceAvailabilityDTO set(String key, ResourceAvailabilityRequestDTO request,
                                       String username) {
        requireResourceAdmin(username, "set the schedule of");
        if (request == null) {
            throw new BadRequestException("Request body is required");
        }
        Resource resource = requireResource(key);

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

        ResourceAvailability availability = availabilityRepository
                .findByResourceId(resource.getId())
                .orElseGet(() -> ResourceAvailability.builder()
                        .resourceId(resource.getId())
                        .build());
        availability.setDays(days);
        availability.setFromTime(from);
        availability.setToTime(to);
        availability.setTz(zone.getId());
        ResourceAvailability saved = availabilityRepository.save(availability);
        log.info("Availability of resource '{}' set to {} {}-{} {}", resource.getKey(), days,
                ResourceScheduleCalculator.canonicalTime(from),
                ResourceScheduleCalculator.canonicalTime(to), zone.getId());
        return toDTO(saved, resource.getKey());
    }

    // ── Overrides ─────────────────────────────────────────────────────────────

    /**
     * Add a temporary exception. The window is absolute and expires on its own — there is
     * no reaper and no flag, because expiry is the comparison {@code now < toAt}.
     */
    @Transactional
    public ResourceOverrideDTO addOverride(String key, ResourceOverrideRequestDTO request,
                                           String username) {
        requireResourceAdmin(username, "change the availability of");
        if (request == null) {
            throw new BadRequestException("Request body is required");
        }
        Resource resource = requireResource(key);
        ResourceAvailability schedule = availabilityRepository
                .findByResourceId(resource.getId()).orElse(null);
        // A naive date-time has to be read somewhere. The resource's own zone is the
        // answer a human typing "dnes do 23:00" expects; UTC is the fallback when the
        // resource has no zone to read it in.
        ZoneId zone = ResourceScheduleCalculator.parseZone(
                schedule == null ? null : schedule.zoneId());

        String end = endOfOverride(request);
        Instant to = ResourceScheduleCalculator.parseInstant(end, zone, "to");
        Instant from = request.getFrom() == null || request.getFrom().isBlank()
                ? clock.instant()
                : ResourceScheduleCalculator.parseInstant(request.getFrom(), zone, "from");
        if (!to.isAfter(from)) {
            throw new BadRequestException("to must be later than from — an override that "
                    + "ends before it starts applies to nothing", "to");
        }
        String mode = overrideMode(request.getMode());
        String note = requireNote(request.getNote());

        // No `.state(...)`: the activity flag of a new exception is 'open', set in
        // @PrePersist. MR1 has no operation that closes a row, and a caller-supplied
        // 'closed' would create a row that is born closed and applies to nothing.
        ResourceOverride saved = overrideRepository.save(ResourceOverride.builder()
                .resourceId(resource.getId())
                .fromAt(ResourceScheduleCalculator.toUtcLocal(from))
                .toAt(ResourceScheduleCalculator.toUtcLocal(to))
                .mode(mode)
                .note(note)
                .build());
        log.info("Override {} added for resource '{}': {}..{} mode={}", saved.getId(),
                resource.getKey(), saved.getFromAt(), saved.getToAt(), mode);
        return toOverrideDTO(saved, resource.getKey(), clock.instant());
    }

    /**
     * The window's end, spelled {@code to} or {@code until}. Both present with different
     * values is a caller holding two answers to one question, so it is a 400 rather than
     * a silent precedence.
     */
    private String endOfOverride(ResourceOverrideRequestDTO request) {
        String to = request.getTo();
        String until = request.getUntil();
        boolean hasTo = to != null && !to.isBlank();
        boolean hasUntil = until != null && !until.isBlank();
        if (hasTo && hasUntil && !to.trim().equals(until.trim())) {
            throw new BadRequestException("to and until are the same field and were given "
                    + "different values ('" + to + "' vs '" + until + "')", "until");
        }
        if (hasTo) {
            return to;
        }
        if (hasUntil) {
            return until;
        }
        throw new BadRequestException("an override needs an end — give 'to' or 'until', "
                + "e.g. '2026-11-25T23:00:00+01:00'", "to");
    }

    /**
     * The direction of the exception, and it has to be said. There is no default: a
     * caller who forgot the field would otherwise get an {@code on} window when they
     * meant maintenance, which is the one mistake an availability API must not make
     * silently. A missing value and an unknown one are both a 400 naming the field and
     * listing the two values that exist.
     */
    private String overrideMode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException("mode is required — 'on' makes the resource "
                    + "available for the window, 'off' takes it away (maintenance). There "
                    + "is no default: an exception that does not state its direction is "
                    + "not an instruction.", "mode");
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (ResourceOverride.MODE_ON.equals(value) || ResourceOverride.MODE_OFF.equals(value)) {
            return value;
        }
        throw new BadRequestException("mode '" + raw + "' is not an override mode — "
                + "use 'on' (available for the window) or 'off' (not available, e.g. "
                + "maintenance)", "mode");
    }

    private String requireNote(String note) {
        if (note == null) {
            return null;
        }
        if (note.length() > MAX_NOTE_LENGTH) {
            throw new BadRequestException("note must be at most " + MAX_NOTE_LENGTH
                    + " characters", "note");
        }
        return note;
    }

    // ── The computed future ───────────────────────────────────────────────────

    /**
     * "Is it up now, and when does that change?" — the recurring window and the
     * overrides that are not over yet, evaluated at the current instant.
     *
     * @param transitions how many flips to return; null →
     *                    {@link ResourceScheduleCalculator#DEFAULT_TRANSITIONS}
     */
    public ResourceScheduleDTO schedule(String key, Integer transitions) {
        Resource resource = requireResource(key);
        int limit = requireLimit(transitions);
        ResourceAvailability availability = availabilityRepository
                .findByResourceId(resource.getId()).orElse(null);

        ZoneId zone = ResourceScheduleCalculator.parseZone(
                availability == null ? null : availability.zoneId());
        // The instant comes from the injected clock, and the zone still comes from the
        // resource: `ofInstant` reads the clock's instant, never its zone, so a fixed
        // clock and the system clock give the same answer at the same instant.
        ZonedDateTime now = ZonedDateTime.ofInstant(clock.instant(), zone);

        List<Interval> overrides = new ArrayList<>();
        Map<Long, ResourceOverride> rowsById = new HashMap<>();
        for (ResourceOverride override : overrideRepository
                .findByResourceIdAndToAtAfterOrderByFromAtAsc(resource.getId(),
                        ResourceScheduleCalculator.toUtcLocal(now.toInstant()))) {
            overrides.add(toInterval(override));
            rowsById.put(override.getId(), override);
        }

        Evaluation evaluation = ResourceScheduleCalculator.evaluate(
                availability == null ? null : availability.getDays(),
                availability == null ? null : availability.getFromTime(),
                availability == null ? null : availability.getToTime(),
                zone, overrides, now, limit);

        List<ResourceTransitionDTO> transitions1 = new ArrayList<>();
        for (Transition transition : evaluation.transitions()) {
            transitions1.add(ResourceTransitionDTO.builder()
                    .at(ResourceScheduleCalculator.toUtcLocal(transition.at()))
                    .kind(transition.kind())
                    .source(transition.source())
                    .note(transition.note())
                    .atLocal(ZonedDateTime.ofInstant(transition.at(), zone).toString())
                    .build());
        }

        // The active override is reported from the row it came from, not rebuilt from the
        // calculator's interval: the interval carries the direction, and only the row
        // carries the activity flag and the timestamp. Rebuilding would mean inventing
        // those two values in the response.
        ResourceOverrideDTO active = null;
        if (evaluation.activeOverride() != null) {
            ResourceOverride row = rowsById.get(evaluation.activeOverride().overrideId());
            active = row != null
                    ? toOverrideDTO(row, resource.getKey(), now.toInstant())
                    : toOverrideDTO(evaluation.activeOverride(), resource.getKey());
        }

        return ResourceScheduleDTO.builder()
                .resourceKey(resource.getKey())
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

    private Resource requireResource(String key) {
        if (key == null || key.isBlank()) {
            throw new EntityNotFoundException("Resource not found with key: " + key);
        }
        return resourceRepository.findByKey(key.trim())
                .orElseThrow(() -> new EntityNotFoundException("Resource not found with key: "
                        + key));
    }

    /**
     * Exactly the rule {@code ResourceService.requireResourceAdmin} applies to the ledger
     * itself: an ADMIN user whose credential may carry the role (WIKI4AI-141), or a token
     * carrying the {@code admin} scope or its resource-family reduction
     * {@code admin:resources} (WIKI4AI-140). Stated twice on
     * purpose — the two services do not depend on each other — and pinned by
     * {@code ResourceAvailabilityIntegrationTest}, which asserts both answer 403 to the
     * same caller.
     */
    private void requireResourceAdmin(String username, String action) {
        User user = resolveUser(username);
        if (effectiveAdmin.mayActAsAdmin(user)) {
            return;
        }
        List<String> scopes = requestActorResolver.currentIdentity().scopes();
        if (scopes.contains(ApiTokenService.SCOPE_ADMIN)
                || scopes.contains(ApiTokenService.SCOPE_ADMIN_RESOURCES)) {
            return;
        }
        throw new AccessDeniedException("You can only " + action
                + " resources as an ADMIN user or with a token that carries the '"
                + ApiTokenService.SCOPE_ADMIN + "' or '"
                + ApiTokenService.SCOPE_ADMIN_RESOURCES + "' scope");
    }

    /** Null for anonymous callers — the convention every service here uses. */
    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    // ── DTO conversion (manual — no MapStruct, SPEC rule 13) ──────────────────

    private ResourceAvailabilityDTO toDTO(ResourceAvailability availability, String key) {
        return ResourceAvailabilityDTO.builder()
                .resourceId(availability.getResourceId())
                .resourceKey(key)
                .configured(true)
                .days(availability.getDays())
                .from(ResourceScheduleCalculator.canonicalTime(availability.getFromTime()))
                .to(ResourceScheduleCalculator.canonicalTime(availability.getToTime()))
                .tz(availability.zoneId())
                .createdAt(availability.getCreatedAt())
                .updatedAt(availability.getUpdatedAt())
                .build();
    }

    /**
     * The row as the calculator sees it: one interval with a direction. {@code open} is
     * {@code mode=on}; the row's activity flag is not part of the arithmetic and does not
     * travel here.
     */
    private Interval toInterval(ResourceOverride override) {
        return new Interval(
                override.getFromAt().toInstant(ZoneOffset.UTC),
                override.getToAt().toInstant(ZoneOffset.UTC),
                override.isOn(),
                ResourceScheduleCalculator.SOURCE_OVERRIDE,
                override.getNote(),
                override.getId());
    }

    private ResourceOverrideDTO toOverrideDTO(ResourceOverride override, String key,
                                              Instant now) {
        return ResourceOverrideDTO.builder()
                .id(override.getId())
                .resourceId(override.getResourceId())
                .resourceKey(key)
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
     * activity flag and the timestamp belong to the row, and inventing them here would
     * put a value in the response that no stored row has. Reached only if the calculator
     * names an override the service did not load, which it cannot.
     */
    private ResourceOverrideDTO toOverrideDTO(Interval interval, String key) {
        return ResourceOverrideDTO.builder()
                .id(interval.overrideId())
                .resourceKey(key)
                .fromAt(ResourceScheduleCalculator.toUtcLocal(interval.from()))
                .toAt(ResourceScheduleCalculator.toUtcLocal(interval.to()))
                .mode(interval.open() ? ResourceOverride.MODE_ON
                        : ResourceOverride.MODE_OFF)
                .note(interval.note())
                .active(true)
                .build();
    }
}
