package com.wiki4ai.controller;

import com.wiki4ai.dto.VaultReadAuditDTO;
import com.wiki4ai.service.VaultReadAuditQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST controller for the admin overview of the vault read audit (WIKI4AI-148).
 *
 * <h2>The path is deliberately NOT under {@code /api/v1/vault/**}</h2>
 * {@code SecurityConfig} registers the vault matcher ({@code /api/v1/vault/**}) before
 * {@code anyRequest()} and the matcher is first-match-wins: it admits a token carrying a
 * {@code vault:read:} or {@code vault:group:} grant through everything under it. The
 * audit log is evidence about what such tokens read — an agent credential must never
 * reach it, so the endpoint lives outside that matcher, as a flat family of its own
 * (the shape WIKI4AI-263 gave the flat comment read). {@code /api/v1/vault-read-audit}
 * is not matched by {@code /api/v1/vault/**}: the matcher requires the literal segment
 * {@code vault}, and {@code vault-read-audit} is a different single segment.
 *
 * <p>The controller authorizes nothing itself: the ADMIN rule
 * ({@code EffectiveAdmin.mayActAsAdmin} — human session or full {@code admin} scope,
 * never a vault grant, never a {@code read}+{@code write} token inheriting its owner's
 * role) lives in {@code VaultReadAuditQueryService} and is translated to 403 by
 * {@code GlobalExceptionHandler} ({@code AccessDeniedException} → 403,
 * {@code BadRequestException} → 400). SecurityConfig needs no change: the path falls
 * under {@code anyRequest().authenticated()} and the scope ladder lets any
 * read-capable credential through the verb gate — the service gate is what answers the
 * question this endpoint is about.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Vault read audit", description = "Admin nahľad do auditu čítania trezora (WIKI4AI-148)")
public class VaultReadAuditController {

    private final VaultReadAuditQueryService queryService;

    /**
     * Current authenticated username from the SecurityContext, "anonymous" when there is
     * none — the convention every other controller here uses, and the value the services
     * map to "no user".
     */
    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Nahľad do auditu čítania trezora", description =
            "Stránkovaný prehľad riadkov tabuľky vault_read_audit (V50) od najnovšieho — "
                    + "kto z agentov čítal ktorý záznam, kedy, a či išlo o doručené čítanie "
                    + "(granted=true) alebo o sonda mimo grantu (granted=false). Prístup len "
                    + "ADMIN: prihlásená ADMIN relácia alebo token so scope 'admin' "
                    + "(WIKI4AI-141). Token s vault-grantom (vault:read, vault:group) sem "
                    + "nesmie — grant číta záznamy, nie log o tom, kto ich čítal. Filtre "
                    + "actorId, entryId, granted ('true'/'false'), operation "
                    + "(detail|list|search|export); neznáma hodnota filtra → 400. Stránkovanie "
                    + "page (od 0), size (výsledok 50, rozsah 1..100). Odpoveď obsahuje iba "
                    + "metadáta riadka — id, flagy, čas; žiadny obsah ani kľúčové material.")
    @ApiResponse(responseCode = "200", description = "Stránka auditu (najnovšie prvé, aj prázdna)")
    @ApiResponse(responseCode = "400", description = "granted nie je 'true'/'false' alebo operation mimo slovnej zásoby")
    @ApiResponse(responseCode = "401", description = "Neeauthentizovaný volajúci")
    @ApiResponse(responseCode = "403", description = "Volajúci nie je ADMIN s platným poverením (ani vault-grant nestačí)")
    @GetMapping("/api/v1/vault-read-audit")
    public ResponseEntity<Page<VaultReadAuditDTO>> list(
            @Parameter(description = "Filter: čítania pod aktérom s týmto id")
            @RequestParam(name = "actorId", required = false) Long actorId,
            @Parameter(description = "Filter: čítania, ktoré doručili alebo sondovali záznam s týmto id")
            @RequestParam(name = "entryId", required = false) Long entryId,
            @Parameter(description = "Filter: 'true' = doručené čítanie, 'false' = zamietnutá sonda")
            @RequestParam(name = "granted", required = false) String granted,
            @Parameter(description = "Filter: detail | list | search | export")
            @RequestParam(name = "operation", required = false) String operation,
            @Parameter(description = "Strana od 0")
            @RequestParam(name = "page", defaultValue = "0") int page,
            @Parameter(description = "Veľkosť strany (1..100, výsledok 50)")
            @RequestParam(name = "size", defaultValue = "50") int size) {
        return ResponseEntity.ok(queryService.list(actorId, entryId, granted, operation,
                page, size, getCurrentUsername()));
    }
}
