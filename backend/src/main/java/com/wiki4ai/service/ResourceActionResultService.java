package com.wiki4ai.service;

import com.wiki4ai.dto.ResourceActionResultDTO;
import com.wiki4ai.dto.ResourceActionResultRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Resource;
import com.wiki4ai.model.ResourceAction;
import com.wiki4ai.model.ResourceActionResult;
import com.wiki4ai.repository.ResourceActionResultRepository;
import com.wiki4ai.repository.ResourceRepository;
import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * What an adapter says back about an action it handled (WIKI4AI-251 part E).
 *
 * <h2>The other half of the loop, and still not the doing</h2>
 * {@link ResourceActionService} publishes a declaration; the adapter performs it; this
 * service records what the adapter reported. Wiki still executes nothing — there is no
 * HTTP client, no socket, no process builder here, and nothing in this class reads a
 * status and acts on it. A report is a sentence received, not an instruction obeyed.
 * Without this half the feature is a question with no answer: an operator can see that
 * wiki declared something and cannot see whether anything happened.
 *
 * <h2>Access rule — deliberately not the declaration's rule</h2>
 * The declaration is written by an ADMIN user or an {@code admin}-scope token, because it
 * decides what happens to a machine. A report is written by the <b>adapter</b>, which
 * holds an ordinary token: the same rule as the declaration would silence exactly the one
 * component that knows what happened on its host, and the feature would record nothing.
 * So: any authenticated caller may report and any authenticated caller may read. That is
 * not a widening — it is the observation that the two writes are different acts. The
 * adapter cannot declare anything with this endpoint, and an admin cannot make the
 * adapter have done something by reporting for it.
 *
 * <h2>Validation is loud, and it does not second-guess the report</h2>
 * The vocabulary of every field is closed and a value outside it is a 400 that names the
 * field and lists what exists — a report nobody can interpret is worse than no report.
 * What is <em>not</em> checked is whether the reported kind matches what the resource has
 * declared right now. The report is about a boundary the adapter read some minutes ago;
 * the declaration may have changed since, and refusing an honest report because the plan
 * moved would destroy the one piece of evidence that it moved. The report keeps its own
 * account of what was done; the declaration keeps its own of what is wanted.
 *
 * <h2>No deduplication here</h2>
 * Deduplication belongs to the adapter, which is the only party that knows whether it
 * already acted, and it keeps its own state file. This table appends. Two rows for one
 * boundary — {@code ok} then {@code skipped_duplicate} — are the proof that the adapter's
 * dedup works, and a unique key here would force the adapter to stop writing that proof.
 */
@Slf4j
@Service
@Transactional(readOnly = true)
public class ResourceActionResultService {

    /** The card's vocabulary for the edge of a window, as a report states it. */
    private static final Set<String> ACTIONS = Set.of(
            ResourceActionService.ACTION_ON_START, ResourceActionService.ACTION_ON_STOP);

    /** The three kinds V45 closed the declaration to — a report uses the same words. */
    private static final Set<String> KINDS = Set.of(
            ResourceAction.KIND_WOL, ResourceAction.KIND_COMMAND, ResourceAction.KIND_WEBHOOK);

    /** The four outcomes, each with a written meaning (see {@link ResourceActionResult}). */
    private static final Set<String> STATUSES = Set.of(
            ResourceActionResult.STATUS_OK,
            ResourceActionResult.STATUS_FAILED,
            ResourceActionResult.STATUS_SKIPPED_ALLOWLIST,
            ResourceActionResult.STATUS_SKIPPED_DUPLICATE);

    /** VARCHAR(500) in V47. The adapter truncates before sending; this refuses after. */
    static final int MAX_DETAIL = 500;

    /** VARCHAR(64) in V47. */
    static final int MAX_ADAPTER = 64;

    /** Default and ceiling of {@code GET .../action-results?limit=}. */
    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 100;

    private final ResourceRepository resourceRepository;
    private final ResourceActionResultRepository resultRepository;

    public ResourceActionResultService(ResourceRepository resourceRepository,
                                       ResourceActionResultRepository resultRepository) {
        this.resourceRepository = resourceRepository;
        this.resultRepository = resultRepository;
    }

    /**
     * Append one report. Unknown key → 404; a value outside a closed vocabulary → 400
     * naming the field and the values that exist.
     *
     * <p>There is no idempotency key and no upsert: the adapter's own state file is what
     * stops it reporting twice, and a report that arrives twice is the log saying so.
     */
    @Transactional
    public ResourceActionResultDTO record(String key, ResourceActionResultRequestDTO request) {
        if (request == null) {
            throw new BadRequestException("Request body is required — send "
                    + "{\"action\": \"on_start\", \"kind\": \"wol\", \"at\": \"2026-11-23T07:00:00Z\", "
                    + "\"status\": \"ok\", \"detail\": \"…\", \"adapter\": \"mac-mini\"}", "body");
        }
        Resource resource = requireResource(key);

        String action = requireOneOf(request.getAction(), ACTIONS, "action",
                "'on_start' or 'on_stop' — the same words the due-actions row used");
        String kind = requireOneOf(request.getKind(), KINDS, "kind",
                "'wol', 'command' or 'webhook'");
        String status = requireOneOf(request.getStatus(), STATUSES, "status",
                "'ok', 'failed', 'skipped_allowlist' or 'skipped_duplicate'");

        // Naive means UTC, the rule `due-actions?now=` already uses: the boundary is an
        // instant, and the adapter that read it is not necessarily in the resource's zone.
        LocalDateTime at = ResourceScheduleCalculator.toUtcLocal(
                ResourceScheduleCalculator.parseInstant(request.getAt(), ZoneOffset.UTC, "at"));

        String detail = optional(request.getDetail(), MAX_DETAIL, "detail");
        String adapter = optional(request.getAdapter(), MAX_ADAPTER, "adapter");

        ResourceActionResult saved = resultRepository.save(ResourceActionResult.builder()
                .resourceId(resource.getId())
                .direction(ResourceActionService.ACTION_ON_START.equals(action)
                        ? ResourceAction.DIRECTION_START : ResourceAction.DIRECTION_STOP)
                .kind(kind)
                .boundaryAt(at)
                .status(status)
                .detail(detail)
                .adapter(adapter)
                .build());

        log.info("resource {} action-result: {} {} at {} status {}", resource.getKey(), action,
                kind, at, status);
        return toDTO(resource, saved);
    }

    /**
     * The newest reports of one resource, newest first. Unknown key → 404. A limit outside
     * 1..100 → 400: this is the table that grows by one row per boundary per resource per
     * day, so "give me everything" is the one query it must not answer.
     */
    public List<ResourceActionResultDTO> list(String key, String limitRaw) {
        Resource resource = requireResource(key);
        int limit = parseLimit(limitRaw);
        return resultRepository
                .findByResourceIdOrderByCreatedAtDescIdDesc(resource.getId(),
                        PageRequest.of(0, limit))
                .stream()
                .map(row -> toDTO(resource, row))
                .toList();
    }

    // ── Validation ────────────────────────────────────────────────────────────

    /** A closed vocabulary, enforced before anything is stored, with the values in the 400. */
    private String requireOneOf(String raw, Set<String> allowed, String field, String how) {
        if (raw == null || raw.isBlank()) {
            throw new BadRequestException(field + " is required — " + how, field);
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (!allowed.contains(value)) {
            throw new BadRequestException(field + " '" + raw + "' is not one of "
                    + String.join(", ", new java.util.TreeSet<>(allowed)) + " — " + how, field);
        }
        return value;
    }

    /** Optional free text: blank becomes null, too long is a 400 that names the limit. */
    private String optional(String raw, int max, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if (value.length() > max) {
            throw new BadRequestException(field + " is " + value.length() + " characters, at most "
                    + max + " — send one sentence, not a log; truncate it before posting", field);
        }
        return value;
    }

    private int parseLimit(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_LIMIT;
        }
        int limit;
        try {
            limit = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new BadRequestException("limit '" + raw + "' is not a number between 1 and "
                    + MAX_LIMIT, "limit");
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BadRequestException("limit must be between 1 and " + MAX_LIMIT
                    + ", got " + limit, "limit");
        }
        return limit;
    }

    private Resource requireResource(String key) {
        if (key == null || key.isBlank()) {
            // 404 and not 400: an empty `{key}` segment is "no such resource", which is
            // what ResourceActionService answers for the same path shape.
            throw new EntityNotFoundException("Resource not found with key: " + key);
        }
        return resourceRepository.findByKey(key.trim())
                .orElseThrow(() -> new EntityNotFoundException(
                        "Resource not found with key: " + key));
    }

    private ResourceActionResultDTO toDTO(Resource resource, ResourceActionResult row) {
        return ResourceActionResultDTO.builder()
                .id(row.getId())
                .resourceId(row.getResourceId())
                .resourceKey(resource.getKey())
                .action(ResourceAction.DIRECTION_START.equals(row.getDirection())
                        ? ResourceActionService.ACTION_ON_START : ResourceActionService.ACTION_ON_STOP)
                .kind(row.getKind())
                .at(row.getBoundaryAt())
                .status(row.getStatus())
                .detail(row.getDetail())
                .adapter(row.getAdapter())
                .createdAt(row.getCreatedAt())
                .build();
    }
}
