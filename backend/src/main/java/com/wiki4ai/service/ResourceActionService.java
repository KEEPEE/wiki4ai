package com.wiki4ai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ResourceActionDTO;
import com.wiki4ai.dto.ResourceActionRequestDTO;
import com.wiki4ai.dto.ResourceActionsDTO;
import com.wiki4ai.dto.ResourceActionsRequestDTO;
import com.wiki4ai.dto.ResourceDueActionDTO;
import com.wiki4ai.dto.ResourceDueActionsDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Resource;
import com.wiki4ai.model.ResourceAction;
import com.wiki4ai.model.ResourceAvailability;
import com.wiki4ai.model.ResourceOverride;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ResourceActionRepository;
import com.wiki4ai.repository.ResourceAvailabilityRepository;
import com.wiki4ai.repository.ResourceOverrideRepository;
import com.wiki4ai.repository.ResourceRepository;
import com.wiki4ai.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import com.wiki4ai.service.ResourceScheduleCalculator.Interval;
import com.wiki4ai.service.ResourceScheduleCalculator.Transition;

/**
 * Declared actions on the edges of a resource's window, and the sweep that turns them
 * into "run these now" (WIKI4AI-251 MR2).
 *
 * <h2>Wiki declares; an adapter executes</h2>
 * This service stores a declaration and publishes it. It never wakes a machine, never
 * opens a shell, never posts a webhook — there is no HTTP client, no SSH, no magic
 * packet anywhere in it, and adding one would need credentials for hosts this deployment
 * has no business holding. The adapter (the Mac mini WoL box, the night-off switch on
 * .207) reads {@code GET /api/v1/resources/due-actions} and performs the action. That
 * split is why the row is data: the wiki can be wrong about a host without ever having
 * touched it, and the thing that touches it is a separate piece of software with its own
 * credentials and its own audit trail.
 *
 * <h2>Why an action has no instant of its own</h2>
 * WHEN belongs to the schedule, not to the declaration. {@code ResourceScheduleCalculator}
 * computes the boundary from the recurring window plus the overrides in force; a copy of
 * that instant on the action row would go stale the moment an override was added. So the
 * row says "at the open edge of my window, wake me", and the sweep resolves which edge
 * falls where the adapter is looking.
 *
 * <h2>Validation is per kind, and a bad payload is a loud 400</h2>
 * {@code kind} selects which payload keys are mandatory, and the service refuses anything
 * else — a missing key, an unknown key, a value of the wrong shape. A payload that is
 * stored without being checked is a row that looks configured and does nothing when the
 * adapter reads it, which is the failure mode this whole endpoint exists to avoid.
 *
 * <h2>Access rule — restated, not imported</h2>
 * Read: any authenticated caller (the adapter holds an ordinary token). Write: an ADMIN
 * user or a token with the {@code admin} scope — the same authority that writes the
 * schedule and the ledger, because an action is what makes a schedule have consequences.
 */
@Slf4j
@Service
@Transactional(readOnly = true)
public class ResourceActionService {

    /**
     * A MAC address as it is actually typed: six hex octets separated by colons, any
     * case. Dashes and dots are not accepted — one spelling, stated in the 400, is
     * cheaper than a normaliser that has to guess what "aa-bb-cc-dd-ee-ff" meant.
     */
    private static final Pattern MAC = Pattern.compile("^([0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}$");

    /** Payload keys each kind accepts. Anything else is refused, not ignored. */
    private static final Map<String, Set<String>> ALLOWED_KEYS = Map.of(
            ResourceAction.KIND_WOL, Set.of("mac"),
            ResourceAction.KIND_COMMAND, Set.of("host", "cmd"),
            ResourceAction.KIND_WEBHOOK, Set.of("url"));

    /** The order payload keys are stored in, so the same declaration stores identically. */
    private static final Map<String, List<String>> CANONICAL_ORDER = Map.of(
            ResourceAction.KIND_WOL, List.of("mac"),
            ResourceAction.KIND_COMMAND, List.of("host", "cmd"),
            ResourceAction.KIND_WEBHOOK, List.of("url"));

    private final ResourceRepository resourceRepository;
    private final ResourceActionRepository actionRepository;
    private final ResourceAvailabilityRepository availabilityRepository;
    private final ResourceOverrideRepository overrideRepository;
    private final UserRepository userRepository;
    private final RequestActorResolver requestActorResolver;
    private final EffectiveAdmin effectiveAdmin;
    private final ObjectMapper objectMapper;

    /**
     * Half-width of the boundary window {@code due-actions} sweeps. Two minutes is the
     * card's number; it is configurable for the same reason the presence threshold is —
     * an adapter that polls every five minutes needs a wider net than one that polls
     * every thirty seconds, and neither should mean a code change.
     *
     * <p>WIKI4AI-257 exposed the trap in that sentence: widening the symmetric band is
     * the wrong lever for a five-minute poll, because a band of ±2 minutes is four
     * minutes wide and five-minute polls leave gaps no half-width short of 2.5 minutes
     * would close — and at that width every boundary is offered five times over. The
     * right lever is {@code since}: the caller names how far back its own last run was,
     * which reaches into the past without pretending to know the future.
     */
    @Value("${wiki4ai.availability.due-window-minutes:2}")
    private int dueWindowMinutes = 2;

    /**
     * How far back {@code since} is allowed to pull the sweep (WIKI4AI-257), in minutes.
     *
     * <p>The cap exists because the answer is computed, not stored: every extra minute of
     * lookback is more schedule arithmetic per resource per poll, and an adapter whose
     * state.json is months old would ask for a year of boundaries on every one of its
     * five-minute runs. Fifteen minutes covers the interval the README recommends with
     * room for a missed run or two, which is the honest size of the promise: a host that
     * was offline for a day is not going to be woken for a boundary it missed a day ago,
     * and the cap says so out loud through {@code sinceCapped} instead of answering
     * "nothing was due".
     */
    @Value("${wiki4ai.availability.due-lookback-max-minutes:15}")
    private int dueLookbackMaxMinutes = 15;

    /**
     * The clock every "now" here comes from ({@code ClockConfig}). A test replaces this
     * one bean and the sweep stops depending on the hour the suite ran at.
     */
    private final Clock clock;

    public ResourceActionService(ResourceRepository resourceRepository,
                                 ResourceActionRepository actionRepository,
                                 ResourceAvailabilityRepository availabilityRepository,
                                 ResourceOverrideRepository overrideRepository,
                                 UserRepository userRepository,
                                 RequestActorResolver requestActorResolver,
                                 EffectiveAdmin effectiveAdmin,
                                 ObjectMapper objectMapper,
                                 Clock clock) {
        this.resourceRepository = resourceRepository;
        this.actionRepository = actionRepository;
        this.availabilityRepository = availabilityRepository;
        this.overrideRepository = overrideRepository;
        this.userRepository = userRepository;
        this.requestActorResolver = requestActorResolver;
        this.effectiveAdmin = effectiveAdmin;
        this.objectMapper = objectMapper;
        this.clock = clock == null ? Clock.systemDefaultZone() : clock;
    }

    // ── Read / write of the declaration ───────────────────────────────────────

    /**
     * Both edges of one resource. Unknown key → 404. No actions → 200 with two nulls:
     * "nothing declared" is the state every resource is in until somebody declares
     * something, and a 404 would make it indistinguishable from "no such resource".
     */
    public ResourceActionsDTO get(String key) {
        Resource resource = requireResource(key);
        return toDTO(resource, actionRepository.findByResourceIdOrderByDirectionAsc(
                resource.getId()));
    }

    /**
     * Replace both edges at once (PUT, not PATCH). A direction the body does not carry is
     * removed — a patch would leave an old {@code on_stop} instruction running after its
     * author meant to drop it, and an adapter cannot tell "still wanted" from "forgotten".
     */
    @Transactional
    public ResourceActionsDTO set(String key, ResourceActionsRequestDTO request, String username) {
        requireResourceAdmin(username, "set the actions of");
        if (request == null) {
            throw new BadRequestException("Request body is required — send "
                    + "{\"onStart\": {...}, \"onStop\": {...}}; a direction may be null, "
                    + "which removes that edge");
        }
        Resource resource = requireResource(key);

        writeEdge(resource, ResourceAction.DIRECTION_START, request.getOnStart());
        writeEdge(resource, ResourceAction.DIRECTION_STOP, request.getOnStop());

        return toDTO(resource, actionRepository.findByResourceIdOrderByDirectionAsc(
                resource.getId()));
    }

    /** One edge: validate and replace, or delete when the body says "no action here". */
    private void writeEdge(Resource resource, String direction, ResourceActionRequestDTO edge) {
        Optional<ResourceAction> existing =
                actionRepository.findByResourceIdAndDirection(resource.getId(), direction);
        if (edge == null) {
            existing.ifPresent(actionRepository::delete);
            return;
        }
        String kind = requireKind(edge.getKind());
        String payload = validatePayload(kind, edge.getPayload());

        ResourceAction action = existing.orElseGet(() -> ResourceAction.builder()
                .resourceId(resource.getId())
                .direction(direction)
                .build());
        action.setKind(kind);
        action.setPayload(payload);
        if (existing.isEmpty()) {
            actionRepository.save(action);
        }
        // A managed entity found in the persistence context needs no save: the flush
        // writes the changed columns. Saving it again would be a second statement for
        // the same row, not a second change.
    }

    // ── The sweep an adapter polls ────────────────────────────────────────────

    /**
     * Every declared action whose boundary falls inside
     * {@code [now - dueWindowMinutes, now + dueWindowMinutes]}.
     *
     * <p>The window is symmetric and inclusive on both sides, and the past half is not a
     * courtesy: an adapter that polls every minute and a boundary that lands between two
     * polls is exactly the case the card names ("akcie, ktoré má adaptér spustiť
     * práve teraz"). A boundary is reported for as long as it is inside the net, and the
     * row carries {@code at} so the adapter can deduplicate on the boundary itself rather
     * than on when it happened to wake up.
     *
     * <p>A resource with an action but no schedule contributes nothing. Without a window
     * there is no edge, and "always available" has no open and no close to act on — that
     * is an honest empty answer, not a missing configuration.
     *
     * @param nowRaw optional ISO 8601 instant; a naive value is read as UTC, because this
     *               query spans resources whose windows live in different zones
     */
    public ResourceDueActionsDTO dueActions(String nowRaw) {
        return dueActions(nowRaw, null);
    }

    /**
     * The same sweep, with the caller naming how far back its own last run was.
     *
     * <p>WIKI4AI-257 is the reason this exists. The symmetric band answers "what is due
     * around now", and an adapter on a timer is not asking that question — it is asking
     * "what became due since I last looked". With a ±2 minute band and a five-minute
     * timer, a boundary at 21:30 falls between the poll at 21:28 and the poll at 21:33
     * and is never offered to anyone: the power-off the owner declared simply does not
     * happen. The first deployment worked around it by polling every 60 seconds, which
     * is a workaround that costs a sweep per minute forever and still assumes the timer
     * never stalls.
     *
     * <p>{@code since} makes the past bound the caller's rather than the server's guess.
     * It is clamped to {@code dueLookbackMaxMinutes} before it is used, and when the clamp
     * bites the answer says so ({@code sinceCapped}) — a stale state.json must not turn
     * into a year of schedule arithmetic on every poll, and it must not quietly look like
     * "nothing was due" either.
     *
     * <p>Nothing about the future bound moves. The adapter is not asking what will be due,
     * and widening the future half would only offer the same boundary more times.
     *
     * @param nowRaw   optional ISO 8601 instant; naive → UTC (the server's clock otherwise)
     * @param sinceRaw optional ISO 8601 instant, the caller's previous run. Naive → UTC.
     *                 Later than {@code now} → 400: a state.json timestamp in the future
     *                 means the host's clock and the server's disagree, and that is a
     *                 broken clock to fix, not a band to ask for.
     */
    public ResourceDueActionsDTO dueActions(String nowRaw, String sinceRaw) {
        Instant now = nowRaw == null || nowRaw.isBlank()
                ? clock.instant()
                : ResourceScheduleCalculator.parseInstant(nowRaw, ZoneOffset.UTC, "now");
        int minutes = Math.max(0, dueWindowMinutes);
        Instant from = now.minusSeconds(minutes * 60L);
        Instant to = now.plusSeconds(minutes * 60L);
        Boolean sinceCapped = null;

        if (sinceRaw != null && !sinceRaw.isBlank()) {
            Instant since = ResourceScheduleCalculator.parseInstant(
                    sinceRaw, ZoneOffset.UTC, "since");
            if (since.isAfter(now)) {
                throw new BadRequestException("since '" + sinceRaw + "' is after now '"
                        + ResourceScheduleCalculator.toUtcLocal(now) + "' — this sweep looks "
                        + "back from the instant it answers for, so a since in the future is "
                        + "a clock disagreement between the adapter's host and the server. "
                        + "Fix the clock; do not ask for a band that has not happened yet",
                        "since");
            }
            Instant floor = now.minusSeconds(Math.max(0, dueLookbackMaxMinutes) * 60L);
            sinceCapped = since.isBefore(floor);
            if (sinceCapped) {
                since = floor;
            }
            if (since.isBefore(from)) {
                from = since;
            }
        }

        List<ResourceAction> declared = actionRepository.findAllByOrderByResourceIdAscDirectionAsc();
        List<ResourceDueActionDTO> due = new ArrayList<>();
        if (declared.isEmpty()) {
            return empty(now, minutes, from, to, sinceCapped);
        }

        // Group once per resource: the sweep asks one question per resource ("which of
        // its edges fall in the net"), not one per action.
        Map<Long, Map<String, ResourceAction>> byResource = new TreeMap<>();
        for (ResourceAction action : declared) {
            byResource.computeIfAbsent(action.getResourceId(), id -> new LinkedHashMap<>())
                    .put(action.getDirection(), action);
        }

        for (Map.Entry<Long, Map<String, ResourceAction>> entry : byResource.entrySet()) {
            Long resourceId = entry.getKey();
            Optional<Resource> resource = resourceRepository.findById(resourceId);
            if (resource.isEmpty()) {
                // The FK is ON DELETE CASCADE, so this cannot happen while the FK holds.
                // Skipping is still the right answer if a row outlives its resource by
                // some path this service does not know about: an action nobody can name
                // is not something to hand an adapter.
                continue;
            }
            Optional<ResourceAvailability> schedule =
                    availabilityRepository.findByResourceId(resourceId);
            if (schedule.isEmpty()) {
                continue;
            }
            List<Interval> overrides = new ArrayList<>();
            for (ResourceOverride override : overrideRepository
                    .findByResourceIdAndToAtAfterOrderByFromAtAsc(resourceId,
                            ResourceScheduleCalculator.toUtcLocal(from))) {
                overrides.add(toInterval(override));
            }
            for (Transition transition : ResourceScheduleCalculator.boundariesWithin(
                    schedule.get().getDays(),
                    schedule.get().getFromTime(),
                    schedule.get().getToTime(),
                    java.time.ZoneId.of(schedule.get().zoneId()),
                    overrides, from, to, ResourceScheduleCalculator.MAX_TRANSITIONS)) {
                String direction = ResourceScheduleCalculator.KIND_OPEN.equals(transition.kind())
                        ? ResourceAction.DIRECTION_START
                        : ResourceAction.DIRECTION_STOP;
                ResourceAction action = entry.getValue().get(direction);
                if (action == null) {
                    // The edge exists, nothing was declared for it. That is a decision,
                    // not a gap: a resource may be woken on open and left alone on close.
                    continue;
                }
                due.add(ResourceDueActionDTO.builder()
                        .resourceKey(resource.get().getKey())
                        .action(ResourceAction.DIRECTION_START.equals(direction)
                                ? ACTION_ON_START : ACTION_ON_STOP)
                        .kind(action.getKind())
                        .payload(readPayload(action.getPayload()))
                        .at(ResourceScheduleCalculator.toUtcLocal(transition.at()))
                        .source(transition.source())
                        .note(transition.note())
                        .build());
            }
        }

        due.sort(Comparator.comparing(ResourceDueActionDTO::getAt)
                .thenComparing(ResourceDueActionDTO::getResourceKey));
        return ResourceDueActionsDTO.builder()
                .now(ResourceScheduleCalculator.toUtcLocal(now))
                .windowMinutes(minutes)
                .windowStart(ResourceScheduleCalculator.toUtcLocal(from))
                .windowEnd(ResourceScheduleCalculator.toUtcLocal(to))
                .sinceCapped(sinceCapped)
                .actions(due)
                .build();
    }

    /** The card's vocabulary for the {@code action} field of a due-actions row. */
    public static final String ACTION_ON_START = "on_start";

    /** The card's vocabulary for the {@code action} field of a due-actions row. */
    public static final String ACTION_ON_STOP = "on_stop";

    /**
     * The empty answer. It still names the band it swept (WIKI4AI-257): "no actions" is
     * only a fact about a stated interval, and an adapter that cannot see the interval
     * cannot tell an empty schedule from a sweep that never reached the boundary it was
     * waiting for.
     */
    private ResourceDueActionsDTO empty(Instant now, int minutes, Instant from, Instant to,
                                        Boolean sinceCapped) {
        return ResourceDueActionsDTO.builder()
                .now(ResourceScheduleCalculator.toUtcLocal(now))
                .windowMinutes(minutes)
                .windowStart(ResourceScheduleCalculator.toUtcLocal(from))
                .windowEnd(ResourceScheduleCalculator.toUtcLocal(to))
                .sinceCapped(sinceCapped)
                .actions(List.of())
                .build();
    }

    // ── Validation ────────────────────────────────────────────────────────────

    private String requireKind(String kind) {
        if (kind == null || kind.isBlank()) {
            throw new BadRequestException("kind is required — one of '"
                    + ResourceAction.KIND_WOL + "', '" + ResourceAction.KIND_COMMAND
                    + "', '" + ResourceAction.KIND_WEBHOOK + "'", "kind");
        }
        String normalized = kind.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_KEYS.containsKey(normalized)) {
            throw new BadRequestException("Unknown kind '" + kind + "' — the kinds that exist "
                    + "are 'wol' (payload {\"mac\": \"AA:BB:CC:DD:EE:FF\"}), 'command' "
                    + "(payload {\"host\": \"...\", \"cmd\": \"...\"}) and 'webhook' "
                    + "(payload {\"url\": \"https://...\"})", "kind");
        }
        return normalized;
    }

    /**
     * Check the payload against its kind and return the canonical JSON text to store.
     * Every rejection names the key and shows what was sent, because the caller is a
     * human typing a MAC address or an operator pasting a URL, and "invalid payload"
     * tells neither of them which character was wrong.
     */
    private String validatePayload(String kind, Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            throw new BadRequestException("payload is required for kind '" + kind + "' — it "
                    + "must carry " + allowedKeysList(kind), "payload");
        }
        Set<String> allowed = ALLOWED_KEYS.get(kind);
        for (String key : payload.keySet()) {
            if (key == null || !allowed.contains(key)) {
                throw new BadRequestException("payload of kind '" + kind + "' does not use key '"
                        + key + "' — the keys it accepts are " + allowedKeysList(kind),
                        "payload");
            }
        }

        Map<String, Object> canonical = new LinkedHashMap<>();
        switch (kind) {
            case ResourceAction.KIND_WOL: {
                String mac = requireText(payload, kind, "mac");
                if (!MAC.matcher(mac).matches()) {
                    throw new BadRequestException("payload.mac '" + mac
                            + "' is not a MAC address — expected six hex octets separated by "
                            + "colons, like 'AA:BB:CC:DD:EE:FF'", "payload.mac");
                }
                canonical.put("mac", mac.toUpperCase(Locale.ROOT));
                break;
            }
            case ResourceAction.KIND_COMMAND: {
                String host = requireText(payload, kind, "host");
                String cmd = requireText(payload, kind, "cmd");
                canonical.put("host", host);
                canonical.put("cmd", cmd);
                break;
            }
            case ResourceAction.KIND_WEBHOOK: {
                String url = requireText(payload, kind, "url");
                URI uri;
                try {
                    uri = new URI(url);
                } catch (URISyntaxException e) {
                    throw new BadRequestException("payload.url '" + url
                            + "' is not a URL — expected http:// or https://", "payload.url");
                }
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (!"http".equals(scheme) && !"https".equals(scheme)) {
                    throw new BadRequestException("payload.url '" + url + "' has scheme '"
                            + (uri.getScheme() == null ? "" : uri.getScheme())
                            + "' — only http and https are accepted", "payload.url");
                }
                if (uri.getHost() == null || uri.getHost().isBlank()) {
                    throw new BadRequestException("payload.url '" + url
                            + "' has no host — expected http:// or https:// with a host",
                            "payload.url");
                }
                canonical.put("url", url);
                break;
            }
            default:
                throw new BadRequestException("Unknown kind '" + kind + "'", "kind");
        }

        try {
            return objectMapper.writeValueAsString(canonical);
        } catch (JsonProcessingException e) {
            // Unreachable for a map of strings; loud rather than silent if it ever is not.
            throw new BadRequestException("payload could not be stored: " + e.getMessage(),
                    "payload");
        }
    }

    /** The accepted keys of a kind, quoted and sorted, for a message a human can act on. */
    private static String allowedKeysList(String kind) {
        return ALLOWED_KEYS.get(kind).stream().sorted()
                .map(k -> "'" + k + "'")
                .collect(Collectors.joining(", "));
    }

    private String requireText(Map<String, Object> payload, String kind, String key) {
        Object value = payload.get(key);
        if (value == null) {
            throw new BadRequestException("payload of kind '" + kind + "' requires '" + key
                    + "' — it is missing", "payload." + key);
        }
        if (!(value instanceof String text)) {
            throw new BadRequestException("payload." + key + " must be a string, got "
                    + value.getClass().getSimpleName(), "payload." + key);
        }
        if (text.isBlank()) {
            throw new BadRequestException("payload." + key + " must not be empty",
                    "payload." + key);
        }
        return text.trim();
    }

    /** Stored JSON text back to an object. A malformed row answers null, never a 500. */
    private Map<String, Object> readPayload(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(json, Map.class);
            return parsed;
        } catch (JsonProcessingException e) {
            log.warn("resource_actions row holds payload that is not JSON: {}", e.getMessage());
            return Map.of();
        }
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
     * The rule {@code ResourceService} and {@code ResourceAvailabilityService} apply to
     * the ledger and the schedule — an ADMIN user whose credential may carry the role
     * (WIKI4AI-141), or a token carrying {@code admin} or its resource-family reduction
     * {@code admin:resources} (WIKI4AI-140). Restated
     * rather than imported so the three do not depend on each other, and pinned by one
     * integration test that asserts all three answer 403 to the same caller.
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

    private User resolveUser(String username) {
        if (username == null || username.isBlank()
                || "anonymous".equals(username) || "anonymousUser".equals(username)) {
            return null;
        }
        return userRepository.findByUsername(username).orElse(null);
    }

    // ── DTO conversion (manual — no MapStruct, SPEC rule 13) ──────────────────

    private ResourceActionsDTO toDTO(Resource resource, List<ResourceAction> rows) {
        ResourceActionDTO start = null;
        ResourceActionDTO stop = null;
        for (ResourceAction row : rows) {
            ResourceActionDTO dto = toActionDTO(row, resource);
            if (ResourceAction.DIRECTION_START.equals(row.getDirection())) {
                start = dto;
            } else if (ResourceAction.DIRECTION_STOP.equals(row.getDirection())) {
                stop = dto;
            }
        }
        return ResourceActionsDTO.builder()
                .resourceId(resource.getId())
                .resourceKey(resource.getKey())
                .onStart(start)
                .onStop(stop)
                .build();
    }

    private ResourceActionDTO toActionDTO(ResourceAction row, Resource resource) {
        return ResourceActionDTO.builder()
                .id(row.getId())
                .resourceId(row.getResourceId())
                .resourceKey(resource.getKey())
                .direction(row.getDirection())
                .kind(row.getKind())
                .payload(readPayload(row.getPayload()))
                .createdAt(row.getCreatedAt())
                .updatedAt(row.getUpdatedAt())
                .build();
    }

    private Interval toInterval(ResourceOverride override) {
        return new Interval(
                override.getFromAt().toInstant(ZoneOffset.UTC),
                override.getToAt().toInstant(ZoneOffset.UTC),
                override.isOn(),
                ResourceScheduleCalculator.SOURCE_OVERRIDE,
                override.getNote(),
                override.getId());
    }

    /** Half-width of the sweep window, as configured — read by tests and by the DTO. */
    public int getDueWindowMinutes() {
        return dueWindowMinutes;
    }

    /** WIKI4AI-257: how far back {@code since} may reach, as configured. */
    public int getDueLookbackMaxMinutes() {
        return dueLookbackMaxMinutes;
    }
}
