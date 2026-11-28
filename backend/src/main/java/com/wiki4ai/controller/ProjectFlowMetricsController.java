package com.wiki4ai.controller;

import com.wiki4ai.dto.ProjectFlowMetricsResponseDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.service.ProjectFlowMetricsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

/**
 * The flow-metrics read of WIKI4AI-270: {@code GET /api/v1/projects/{id}/flow-metrics}
 * — claim→merge, question→answer, review_requested→review, per actor, over a window.
 *
 * <h2>GET only — the WIKI4AI-148 guard, the throughput rule restated</h2>
 * A measurement has no marker to advance: the endpoint writes nothing, moves nothing,
 * and two calls in an unchanged world return the same numbers. It is a new door next
 * to {@link ProjectThroughputController}, not a change of it: the throughput endpoint
 * and its numbers are untouched, exactly as the card demands.
 *
 * <h2>Window parsed by hand — the same three spellings as throughput</h2>
 * Same convention as {@link ProjectThroughputController#throughput}: a bare ISO date,
 * a naive date-time (wall clock in UTC, SPEC rule 11b), or a zone-explicit date-time
 * whose offset names an instant converted to the same moment in UTC (WIKI4AI-262).
 * A typo in {@code from}/{@code to} is a 400 naming the parameter and saying what it
 * expected; for {@code to} a bare date means the end of that day, so the daily report
 * is {@code ?from=<day>&to=<day>}.
 */
@RestController
@RequestMapping("/api/v1/projects")
@RequiredArgsConstructor
@Tag(name = "Project flow metrics", description = "Metriky toku projektu (WIKI4AI-270)")
public class ProjectFlowMetricsController {

    private final ProjectFlowMetricsService projectFlowMetricsService;

    @Operation(summary = "Metriky toku projektu per actor", description = """
             claim→merge, čakanie otázky na odpoveď a čakanie review_requested na \
             review komentár za okno [from, to], zoskupené per actor. Každá metrika \
             má samples, medianSeconds a p90Seconds (nearest-rank, index \
             ceil(0.9*n)-1); bez vzoriek je quantile null, nie 0. Karta bez merged \
             change nie je vzorka; merge sa počíta, keď bol pozorovaný \
             (updated_at riadku state=merged, konvencia WIKI4AI-262), oneskorené \
             zrkadlá flaguje claimToMergeLateMirrorSamples. Otázka bez odpovede s \
             deadline končí na deadline (questionWaitExpiredSamples); bez deadline \
             bez odpovede sa nepočíta. Review komentár uspokojí presne jeden \
             review_requested event. Odvodené z work_item_events, work_item_comments \
             a work_item_changes — nič sa neukladá, migrácia nie je. from/to \
             akceptujú ISO dátum (2026-10-01), ISO dátum a čas (2026-10-01T08:00:00, \
             naívne = UTC) a ISO dátum-čas s offsetom alebo 'Z' \
             (2026-10-01T08:00:00+02:00); offset sa prevádza na rovnaký okamih v UTC. \
             to=2026-10-09 znamená koniec dňa 9. group: jediná hodnota je 'actor'. \
             Prístup: owner projektu, ADMIN alebo actor s rolou viewer a vyššou — \
             pravidlo feedu (WIKI4AI-222). Neexistujúci alebo cudzí private projekt \
             → 404.""")
    @ApiResponse(responseCode = "200", description = "Metriky toku vrátené")
    @ApiResponse(responseCode = "400", description = "Neplatný formát from/to; to skôr ako from; neznáme group")
    @ApiResponse(responseCode = "403", description = "Projekt je verejný, ale nemám v ňom ani rolu viewer")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje alebo je súkromný cudzí")
    @GetMapping("/{projectId}/flow-metrics")
    public ResponseEntity<ProjectFlowMetricsResponseDTO> flowMetrics(
            @Parameter(description = "ID projektu") @PathVariable Long projectId,
            @Parameter(description = "Začiatok okna: 2026-10-01, 2026-10-01T08:00:00 (naívne = UTC) "
                    + "alebo 2026-10-01T08:00:00+02:00 / ...Z (okamih, prevodený na UTC)")
            @RequestParam(required = false) String from,
            @Parameter(description = "Koniec okna: rovnaké tvary ako from; "
                    + "holý dátum znamená koniec dňa")
            @RequestParam(required = false) String to,
            @Parameter(description = "Zoskupenie; jediná hodnota je 'actor' (default)")
            @RequestParam(required = false) String group) {

        LocalDateTime parsedFrom = parseBoundary(from, "from");
        LocalDateTime parsedTo = parseBoundary(to, "to");
        return ResponseEntity.ok(projectFlowMetricsService.flowMetrics(
                projectId, parsedFrom, parsedTo, group, getCurrentUsername()));
    }

    /**
     * Parse one window boundary — the {@link ProjectThroughputController} convention
     * restated verbatim (the helper there is private, and the card forbids touching
     * it): naive date-time, offset date-time and {@code Z} all parse; an offset is
     * converted to the same instant in UTC, which is the zone every TIMESTAMP column
     * here is written in.
     */
    private LocalDateTime parseBoundary(String value, String parameter) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        try {
            return LocalDateTime.parse(text);
        } catch (DateTimeParseException ignored) {
            // Not a naive date-time; an offset or 'Z' is the spelling WIKI4AI-262 hit.
        }
        try {
            return OffsetDateTime.parse(text).atZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        } catch (DateTimeParseException ignored) {
            // Not zone-explicit either; a bare date is the third spelling a caller will use.
        }
        try {
            LocalDate date = LocalDate.parse(text);
            return "to".equals(parameter) ? date.atTime(23, 59, 59, 999_999_999) : date.atStartOfDay();
        } catch (DateTimeParseException e) {
            throw new BadRequestException("Parameter '" + parameter + "' must be an ISO date"
                    + " (2026-10-01), an ISO date and time (2026-10-01T08:00:00), or an ISO"
                    + " date-time with an offset or 'Z' (2026-10-01T08:00:00+02:00);"
                    + " got '" + value + "'");
        }
    }

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }
}
