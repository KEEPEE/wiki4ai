package com.wiki4ai.controller;

import com.wiki4ai.service.AgentBriefService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * WIKI4AI-227: the opening package for an agent relácia, in one call.
 *
 * <p>Deliberately a controller of its own rather than another method on
 * {@link ProjectController}: the project controller is covered by sliced tests that
 * declare a mock for every dependency it has, and adding a dependency there would force
 * every one of those slices to change for an endpoint they do not test. A new controller
 * is additive in the strict sense — no existing mapping, no existing bean graph touched.
 */
@RestController
@RequestMapping("/api/v1/projects")
@RequiredArgsConstructor
@Tag(name = "Agent brief", description = "Úvodný balík pre agenta: pravidlá, plán, moje úlohy, rozhodnutia, ľudia")
public class AgentBriefController {

    /** Markdown, not JSON: the brief is meant to be pasted into an agent, not parsed. */
    private static final MediaType TEXT_MARKDOWN =
            MediaType.parseMediaType("text/markdown;charset=UTF-8");

    private final AgentBriefService agentBriefService;

    @Operation(
            summary = "Úvodný balík pre agenta",
            description = "Zloží tvrdé pravidlá projektu, aktuálny plán, priradené work items "
                    + "vrátane lease, najmladšie platné rozhodnutia a herov projektu do jedného "
                    + "Markdown dokumentu. Zdrojom sú dokumenty a work items, nie kopió promptu — "
                    + "zmena pravidla v dokumente sa prejaví v ďalšom volaní. Dokumenty sa hľadajú "
                    + "podľa názvu (pravidlá / plán / rozhodnutia), dajú sa aj pomenovať parametrom; "
                    + "ak sekciu nájsť nejde, brief povie ktorú a vypíše kandidátov.")
    @ApiResponse(responseCode = "200", description = "Markdown brief vygenerovaný")
    @ApiResponse(responseCode = "400", description = "Pomenovaný dokument alebo handle heru neexistuje")
    @ApiResponse(responseCode = "404", description = "Projekt neexistuje alebo ho volateľ nevidí")
    @GetMapping(value = "/{slug}/agent-brief", produces = "text/markdown;charset=UTF-8")
    public ResponseEntity<String> getAgentBrief(
            @Parameter(description = "Slug projektu") @PathVariable String slug,
            @Parameter(description = "Handle heru, ktorého work items a lease sa majú uviesť")
            @RequestParam(name = "actor", required = false) String actor,
            @Parameter(description = "Slug dokumentu s tvrdými pravidlami")
            @RequestParam(name = "rules", required = false) String rules,
            @Parameter(description = "Slug dokumentu s plánom")
            @RequestParam(name = "plan", required = false) String plan,
            @Parameter(description = "Slug dokumentu s registerom rozhodnutí")
            @RequestParam(name = "decisions", required = false) String decisions) {
        String markdown = agentBriefService.brief(slug, actor, rules, plan, decisions,
                getCurrentUsername());
        return ResponseEntity.ok().contentType(TEXT_MARKDOWN).body(markdown);
    }

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }
}
