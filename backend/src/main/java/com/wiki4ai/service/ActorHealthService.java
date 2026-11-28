package com.wiki4ai.service;

import com.wiki4ai.dto.ActorAlertDTO;
import com.wiki4ai.dto.ActorEventDTO;
import com.wiki4ai.dto.ActorEventRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ActorAlert;
import com.wiki4ai.model.ActorEvent;
import com.wiki4ai.repository.ActorAlertRepository;
import com.wiki4ai.repository.ActorEventRepository;
import com.wiki4ai.repository.ActorRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Health reports of an agent, as its own harness sees them, and the alerts they raise
 * (WIKI4AI-232).
 *
 * <p>The card's acceptance is that the watchdog no longer reads harness log files. That
 * holds only if the platform stores what the adapter posts, decides from it, and answers
 * with the decision — so this service writes the report, evaluates the rules against it,
 * and reads both back.
 *
 * <p>Ownership is not restated here: writing is the same rule heartbeat uses — the
 * actor's owner or an ADMIN — and it is asked of {@link ActorService}, because a second
 * copy of "owner or ADMIN" is how the two drift apart. Reading is open to any
 * authenticated caller, exactly like reading an actor: the registry is shared, and the
 * watchdog is not the actor's owner.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ActorHealthService {

    /** Upper bound of one page, so a caller cannot ask for the whole table. */
    public static final int MAX_PAGE_SIZE = 100;

    /** Percent of context above which a session is worth telling somebody about. */
    static final int DEFAULT_CONTEXT_THRESHOLD = 85;

    /** Failed compactions inside the window that turn a bad minute into an alert. */
    static final int DEFAULT_COMPACTION_THRESHOLD = 2;

    /** How far back the compaction count looks. */
    static final int DEFAULT_COMPACTION_WINDOW_MINUTES = 60;

    /**
     * Thresholds are configuration, not constants: the number that separates "tight"
     * from "about to die" is a guess until the first week of real reports says
     * otherwise, and changing it must not need a release. Field initializers keep a
     * hand-built service working, as {@code ActorService.presenceStaleMinutes} does.
     */
    @Value("${wiki4ai.health.context-threshold:85}")
    private int contextThreshold = DEFAULT_CONTEXT_THRESHOLD;

    @Value("${wiki4ai.health.compaction-threshold:2}")
    private int compactionThreshold = DEFAULT_COMPACTION_THRESHOLD;

    @Value("${wiki4ai.health.compaction-window-minutes:60}")
    private int compactionWindowMinutes = DEFAULT_COMPACTION_WINDOW_MINUTES;

    private final ActorService actorService;
    private final ActorRepository actorRepository;
    private final ActorEventRepository eventRepository;
    private final ActorAlertRepository alertRepository;

    /**
     * Store one health report and evaluate the rules against it. Unknown actor → 404;
     * caller neither owner nor ADMIN → 403; missing {@code eventType} → 400 naming the
     * vocabulary; an unknown type → 400 naming the same vocabulary, because a report
     * that is silently dropped is exactly the failure this card exists to remove;
     * {@code context_usage} without {@code pct} → 400, the type is a number or nothing.
     *
     * <p>Unlike heartbeat there is <b>no throttle</b> here. A heartbeat repeats a fact
     * that is already true; every event is a distinct happening, and the one that
     * matters — a failed compaction — is precisely the one a throttle would swallow.
     */
    @Transactional
    public ActorEventDTO recordEvent(Long actorId, ActorEventRequestDTO dto, String username) {
        Actor actor = actorService.requireOwnedActor(actorId, username, "report events for");

        String eventType = normalizeType(dto == null ? null : dto.getEventType());
        Integer pct = dto == null ? null : dto.getPct();
        if (ActorEvent.TYPE_CONTEXT_USAGE.equals(eventType) && pct == null) {
            throw new BadRequestException(
                    "Event 'context_usage' requires pct — the percent of the context "
                            + "window in use, 0..100", "pct");
        }

        ActorEvent saved = eventRepository.save(ActorEvent.builder()
                .actorId(actor.getId())
                .eventType(eventType)
                .contextPct(pct)
                .detail(trimToNull(dto == null ? null : dto.getDetail()))
                .sessionRef(trimToNull(dto == null ? null : dto.getSessionRef()))
                .build());
        evaluateRules(saved);
        return toDTO(saved);
    }

    /** The log of one actor, newest first; unknown actor → 404. */
    public List<ActorEventDTO> listEvents(Long actorId, int page, int size) {
        if (!actorRepository.existsById(actorId)) {
            throw new EntityNotFoundException("Actor not found with id: " + actorId);
        }
        return pageOf(eventRepository.findByActorIdOrderByIdDesc(actorId, pageRequest(page, size)),
                ActorHealthService::toDTO);
    }

    /** The alerts of one actor, newest first; unknown actor → 404. */
    public List<ActorAlertDTO> listAlerts(Long actorId, int page, int size) {
        if (!actorRepository.existsById(actorId)) {
            throw new EntityNotFoundException("Actor not found with id: " + actorId);
        }
        return pageOf(alertRepository.findByActorIdOrderByIdDesc(actorId, pageRequest(page, size)),
                ActorAlertDTO::from);
    }

    /**
     * The two rules of the card, evaluated against the event that was just stored.
     *
     * <p>Both are written as "what the reader should do", not as a code: the card asks
     * that a repeated compaction failure suggest a checkpoint and a new session, and a
     * suggestion the reader has to reconstruct from a {@code ruleKey} is a suggestion
     * that gets skipped. The sentence is written once here, so the API, the inbox and
     * WIKI4AI-233's channels all carry the same words.
     *
     * <p>One open alert per rule and actor: a rule re-fires on every report that
     * satisfies it, and a director notified per report stops reading them.
     */
    private void evaluateRules(ActorEvent event) {
        if (ActorEvent.TYPE_CONTEXT_USAGE.equals(event.getEventType())
                && event.getContextPct() != null && event.getContextPct() > contextThreshold) {
            raise(event.getActorId(), ActorAlert.RULE_CONTEXT_HIGH,
                    "Kontext agenta je na " + event.getContextPct() + " % (práh "
                            + contextThreshold + " %). Doporučenie: ulož checkpoint a začni "
                            + "novú reláciu skôr, než kompakcia zlyhá.");
        }

        if (ActorEvent.TYPE_COMPACTION_FAILED.equals(event.getEventType())) {
            int failures = eventRepository.countByActorIdAndEventTypeAndCreatedAtAfter(
                    event.getActorId(), ActorEvent.TYPE_COMPACTION_FAILED,
                    LocalDateTime.now().minusMinutes(compactionWindowMinutes));
            if (failures >= compactionThreshold) {
                raise(event.getActorId(), ActorAlert.RULE_COMPACTION_REPEATED,
                        failures + "× compaction_failed za " + compactionWindowMinutes
                                + " min (práh " + compactionThreshold
                                + "). Doporučenie: ulož checkpoint a začni novú reláciu — "
                                + "kontext sa kompakciou nezmestí.");
            }
        }
    }

    private void raise(Long actorId, String ruleKey, String detail) {
        if (alertRepository.existsByActorIdAndRuleKeyAndResolvedFalse(actorId, ruleKey)) {
            return;
        }
        alertRepository.save(ActorAlert.builder()
                .actorId(actorId)
                .ruleKey(ruleKey)
                .detail(detail)
                .resolved(false)
                .build());
    }

    /**
     * Normalize and validate the event type against {@link ActorEvent#TYPES}. The
     * message names the allowed values in both directions — missing and unknown —
     * because the caller is a harness adapter written by somebody who is not reading
     * this file, and a 400 that says only "invalid event_type" sends them back to the
     * logs this card is retiring.
     */
    private String normalizeType(String value) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException(
                    "event_type is required. Allowed values: " + allowedTypes(), "eventType");
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!ActorEvent.TYPES.contains(normalized)) {
            throw new BadRequestException(
                    "Unknown event_type '" + value + "'. Allowed values: " + allowedTypes(),
                    "eventType");
        }
        return normalized;
    }

    /** The vocabulary in a stable order — a message that reorders per run is noise. */
    private static String allowedTypes() {
        return ActorEvent.TYPES.stream().sorted()
                .map(t -> "'" + t + "'")
                .collect(Collectors.joining(", "));
    }

    private static PageRequest pageRequest(int page, int size) {
        return PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE));
    }

    private static <T, R> List<R> pageOf(Page<T> rows, java.util.function.Function<T, R> map) {
        return rows.getContent().stream().map(map).collect(Collectors.toList());
    }

    static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static ActorEventDTO toDTO(ActorEvent event) {
        return ActorEventDTO.builder()
                .id(event.getId())
                .actorId(event.getActorId())
                .eventType(event.getEventType())
                .pct(event.getContextPct())
                .detail(event.getDetail())
                .sessionRef(event.getSessionRef())
                .createdAt(event.getCreatedAt())
                .build();
    }
}
