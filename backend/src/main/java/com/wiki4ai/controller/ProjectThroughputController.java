package com.wiki4ai.controller;

import com.wiki4ai.dto.ProjectThroughputResponseDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.service.ProjectThroughputService;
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
 * The per-actor throughput read of WIKI4AI-247: {@code GET /api/v1/projects/{id}/throughput}.
 *
 * <h2>GET only — the WIKI4AI-148 guard</h2>
 * A measurement has no marker to advance: the endpoint writes nothing, moves nothing,
 * and two calls in an unchanged world return the same numbers.
 *
 * <h2>Window parsed by hand</h2>
 * Same convention as {@link MetricsController}: a typo in {@code from}/{@code to} is a
 * 400 naming the parameter and saying what it expected, not a converter type-mismatch.
 * A bare date is accepted, and for {@code to} it means the end of that day — the
 * daily report of the acceptance criterion is {@code ?from=<day>&to=<day>}.
 *
 * <h2>WIKI4AI-262: an offset or {@code Z} is accepted, and means the instant it names</h2>
 * The incident: a caller read a zone-explicit rendering off one response and fed
 * {@code 2026-11-23T20:52:00+01:00} back in — and got a 400 from a door whose own answer
 * carries {@code fromUtc}. A naive date-time stays what it always was: wall clock in UTC,
 * the zone of every TIMESTAMP column here (SPEC rule 11b). A value with an offset or
 * {@code Z} names an instant, and the instant is converted to UTC — the same moment,
 * one spelling fewer to fear.
 */
@RestController
@RequestMapping("/api/v1/projects")
@RequiredArgsConstructor
@Tag(name = "Project throughput", description = "Priepustnosť agentov na projekt (WIKI4AI-247)")
public class ProjectThroughputController {

    private final ProjectThroughputService projectThroughputService;

    @Operation(summary = "Priepustnosť projektu per actor", description = """
            Uzavreté položky, zlúčené MR (z work_item_changes, WIKI4AI-230), medián \
            work-time (od prvej aktivity po done, WIKI4AI-262) a sekundy nečinnosti \
            za okno [from, to], zoskupené per actor. Odvodené z work_item_events, \
            work_item_comments a work_item_changes — nič sa neukladá, migrácia nie je. \
            from/to akceptujú ISO dátum (2026-10-01), ISO dátum a čas (2026-10-01T08:00:00, \
            naívne = UTC) a ISO dátum-čas s offsetom alebo 'Z' (2026-10-01T08:00:00+02:00); \
            offset sa prevádza na rovnaký okamih v UTC (WIKI4AI-262). \
            to=2026-10-09 znamená koniec dňa 9. group: jediná hodnota je 'actor'. \
            Prístup: owner projektu, ADMIN alebo actor s rolou viewer a vyššou — \
            pravidlo feedu (WIKI4AI-222). Neexistujúci alebo cudzí private projekt → 404.""")
    @ApiResponse(responseCode = "200", description = "Priepustnosť vrátená")
    @ApiResponse(responseCode = "400", description = "Neplatný formát from/to; to skôr ako from; neznáme group")
    @ApiResponse(responseCode = "403", description = "Projekt je verejný, ale nemám v ňom ani rolu viewer")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje alebo je súkromný cudzí")
    @GetMapping("/{projectId}/throughput")
    public ResponseEntity<ProjectThroughputResponseDTO> throughput(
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
        return ResponseEntity.ok(projectThroughputService.throughput(
                projectId, parsedFrom, parsedTo, group, getCurrentUsername()));
    }

    /**
     * Parse one window boundary — the {@link MetricsController} convention, see its javadoc,
     * widened by WIKI4AI-262: naive date-time, offset date-time (CET {@code +01:00}) and
     * {@code Z} all parse; an offset is converted to the same instant in UTC, which is the
     * zone every TIMESTAMP column here is written in.
     */
    private LocalDateTime parseBoundary(String value, String parameter) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        try {
            return LocalDateTime.parse(text);
        } catch (DateTimeParseException ignored) {
            // Not a naive date-time; an offset or 'Z' is the spelling the incident hit.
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
