package com.wiki4ai.controller;

import com.wiki4ai.dto.ApiTokenCreatedDTO;
import com.wiki4ai.dto.ApiTokenDTO;
import com.wiki4ai.dto.TokenCreateRequestDTO;
import com.wiki4ai.service.ApiTokenService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * REST controller for API tokens (WIKI4AI-135 / WIKI4AI-136).
 * Endpoints live under {@code /api/v1/tokens}, which falls under
 * {@code anyRequest().authenticated()} in SecurityConfig — the configuration is
 * deliberately unchanged, and ownership is enforced in {@link ApiTokenService}.
 * <p>
 * The legacy endpoints under {@code /api/v1/auth/token*} stay exactly as they are:
 * they issue and list clear-text JWTs, and existing clients keep working. This
 * controller is the new, hashed, revocable path.
 * <p>
 * The plaintext token appears only in the 201 response of {@code POST /tokens}.
 * No read endpoint returns a plaintext or a hash.
 * <p>
 * <b>WIKI4AI-153 — who may read the inventory.</b> {@code GET /tokens} and
 * {@code GET /tokens/{id}} answer from the caller's account, but a {@code w4a_} token
 * caller without the full {@code admin} scope no longer sees the account's whole
 * credential map: a token bound to an actor sees only rows bound to that same actor
 * (a foreign row is a 404, the same non-confirming answer as a foreign account's), and
 * an unbound token is refused 403 because it has no actor to scope to. Revocation is
 * token management: every token caller without the full {@code admin} scope is refused
 * 403, including on its own id. A human session and an {@code admin}-scope token keep
 * the full inventory. The rules live in {@link ApiTokenService}; the shape of the DTOs
 * is unchanged.
 */
@RestController
@RequestMapping("/api/v1/tokens")
@RequiredArgsConstructor
@Tag(name = "API tokens", description = "Hashované API tokeny — vytvorenie, zoznam, revokácia")
public class TokenController {

    private final ApiTokenService apiTokenService;

    /**
     * Current authenticated username from the SecurityContext. "anonymous" when no
     * authentication is present, which the service turns into a 403 on write paths.
     */
    /**
     * The API-token details of the current request, when it authenticated with a hashed
     * {@code w4a_} token (WIKI4AI-197, REV-2 P0 #6). Empty for a JWT session.
     */
    private java.util.Optional<com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails>
            currentApiToken() {
        return com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails
                .from(SecurityContextHolder.getContext().getAuthentication());
    }

    private String getCurrentUsername() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.isAuthenticated() && auth.getName() != null) {
            return auth.getName();
        }
        return "anonymous";
    }

    @Operation(summary = "Vytvoriť API token", description =
            "Vytvorí nový hashovaný API token (w4a_ + 32 znakov base62). V DB sa uloží iba "
                    + "SHA-256 hash a zobrazovací prefix — plaintext sa vráti práve tu a nikdy viac. "
                    + "Voliteľné: expiresAt (null = nekonečná platnosť), scopes (default read write), "
                    + "actorId (actor, za ktorého token koná). "
                    + "Admin scope na token viazaný na agenta vráti 400. "
                    + "Scope 'admin:resources' (WIKI4AI-140) je zúžený admin len pre správu zdrojov "
                    + "(ledger, availability, override, actions) — na rozdiel od plného 'admin' na "
                    + "agentový token povolený; vault, tokeny, users, escalation policy ani "
                    + "actor-availability nedáva. Neznáma scope (napr. 'admin:resource') je 400.")
    @ApiResponse(responseCode = "201", description = "Token vytvorený — plaintext vrátený iba raz")
    @ApiResponse(responseCode = "400", description = "Chýbajúci name, neznáma scope, neplatný actorId, expiresAt v minulosti")
    @ApiResponse(responseCode = "401", description = "Neprihlásený volajúci")
    @ApiResponse(responseCode = "403", description = "Volajúci je API token — token si nemôže vytvárať ďalšie tokeny")
    @PostMapping
    public ResponseEntity<ApiTokenCreatedDTO> createToken(
            @Valid @RequestBody TokenCreateRequestDTO request) {
        // WIKI4AI-197 (REV-2 P0 #6): a token must not mint tokens. ApiTokenService only
        // refuses the 'admin' scope when an actorId is supplied, so before this commit an
        // agent holding an ordinary read/write token could POST a token with scopes
        // ["admin"] and no actorId, receive its plaintext in the response, and use an
        // administrative credential it was never granted. Self-minting is also how a
        // leaked token makes itself permanent: revoking the leaked row leaves the
        // substitute the agent already minted.
        currentApiToken().ifPresent(details -> {
            throw new org.springframework.security.access.AccessDeniedException(
                    "An API token cannot create another API token: the caller would grant itself scopes it "
                            + "was never issued and a credential that survives revocation of the row it came "
                            + "from. Create tokens from a session (signed-in user), not from a token.");
        });

        ApiTokenCreatedDTO created = apiTokenService.createToken(request, getCurrentUsername());
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @Operation(summary = "Vymeniť legacy named token za hashovaný token", description =
            "WIKI4AI-253: držiteľ starého named API tokena (JWT bez exp claimu, uložený v "
                    + "api_tokens ako token_value) ním vymení nový hashovaný w4a_ token. "
                    + "Starý token sa MUSí odoslať v Authorization: Bearer hlavičke — tá je tá "
                    + "kredencia, ktorá sa vymieňa. Nový token dedí name a scopes starého riadka. "
                    + "Plaintext nového tokenu sa vráti práve tu a iba raz; nikde sa neuchováva. "
                    + "Starý riadok zostáva platný, kým ho vlastník revokuje (revokácia už skutočne "
                    + "funguje). Pripojený w4a_ token sem nesmie: token si nesmie vytvárať tokeny.")
    @ApiResponse(responseCode = "200", description = "Vymenené — plaintext nového tokenu vrátený iba raz")
    @ApiResponse(responseCode = "401", description = "Predložený credential nie je registrovaný legacy token bez exp")
    @ApiResponse(responseCode = "403", description = "Volajúci je API token — token si nemôže vytvárať ďalšie tokeny")
    @PostMapping("/exchange")
    public ResponseEntity<Object> exchangeLegacyToken(
            @Parameter(description = "Authorization: Bearer <legacy named token>")
            @RequestHeader(name = "Authorization", required = false) String authorization) {
        // WIKI4AI-197 (REV-2 P0 #6) still applies: a w4a_ caller may not mint tokens.
        // This endpoint mints, so the token door is closed to it — the exchange exists
        // for the legacy JWT holders the exp rule would otherwise lock out.
        currentApiToken().ifPresent(details -> {
            throw new org.springframework.security.access.AccessDeniedException(
                    "An API token cannot be exchanged for another API token: the caller would grant "
                            + "itself a credential that outlives the row it came from. Exchange a legacy "
                            + "named token by presenting that legacy token, or create a token from a session.");
        });

        // The credential being exchanged is the one the caller is already carrying. It
        // is re-verified in ApiTokenService (signature, type=ACCESS, no exp, live
        // unrevoked api_tokens row); anything else is one indistinguishable 401, so
        // the response cannot be used to probe which legacy tokens exist.
        java.util.Optional<ApiTokenCreatedDTO> exchanged =
                apiTokenService.exchangeLegacyToken(authorization, getCurrentUsername());
        if (exchanged.isEmpty()) {
            java.util.Map<String, String> error = new java.util.LinkedHashMap<>();
            error.put("error", "Invalid or expired JWT token");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(error);
        }
        return ResponseEntity.ok(exchanged.get());
    }

    @Operation(summary = "Zoznam API tokenov", description =
            "Tokeny aktuálneho usera, newest first. Bez plaintextu a bez hashu — id, name, "
                    + "prefix, scopes, expiresAt, revokedAt, lastUsedAt, createdAt. "
                    + "Legacy tokeny (čistý JWT) sú zahrnuté, bez prefixu a scopes. "
                    + "WIKI4AI-153: volajúci s ľudskou reláciou alebo token s plným 'admin' "
                    + "scope vidí celý inventár svojho účtu. w4a_ token viazaný na aktora vidí "
                    + "len riadky viazané na toho istého aktora; w4a_ token bez actora a bez "
                    + "'admin' scope dostane 403 — nemá aktora, na ktorý by inventár zúžil.")
    @ApiResponse(responseCode = "200", description = "Zoznam tokenov")
    @ApiResponse(responseCode = "403", description = "Volajúci je w4a_ token bez plného 'admin' scope a bez viazaného actora (WIKI4AI-153)")
    @ApiResponse(responseCode = "401", description = "Neprihlásený volajúci")
    @GetMapping
    public ResponseEntity<List<ApiTokenDTO>> listTokens() {
        return ResponseEntity.ok(apiTokenService.listTokens(getCurrentUsername()));
    }

    @Operation(summary = "Detail API tokenu", description =
            "Detail jedného tokenu. Cudzí token je vrátený ako 404 — API nikdy nepotvrdí, "
                    + "že dané ID patrí niekomu inému. WIKI4AI-153: w4a_ token viazaný na "
                    + "aktora dostane 404 aj na riadok vlastného účtu, ktorý nie je viazaný "
                    + "na jeho aktora — rovná odpoveď, ktorá nepotvrdzuje existenciu. w4a_ "
                    + "token bez actora a bez 'admin' scope dostane 403.")
    @ApiResponse(responseCode = "200", description = "Token načítaný")
    @ApiResponse(responseCode = "404", description = "Token neexistuje, nepatrí tebe, alebo (WIKI4AI-153) nepatrí tvojmu actorovi")
    @ApiResponse(responseCode = "403", description = "Volajúci je w4a_ token bez plného 'admin' scope a bez viazaného actora (WIKI4AI-153)")
    @ApiResponse(responseCode = "401", description = "Neprihlásený volajúci")
    @GetMapping("/{id}")
    public ResponseEntity<ApiTokenDTO> getToken(
            @Parameter(description = "ID tokenu") @PathVariable Long id) {
        return ResponseEntity.ok(apiTokenService.getToken(id, getCurrentUsername()));
    }

    @Operation(summary = "Rotovať API token", description =
            "WIKI4AI-137: v jednej transakcii revokuje starý token a vytvorí nový s rovnakým "
                    + "name, scopes, actorId a expiresAt. Vznikne teda iba stav, kde starý už neplatí "
                    + "a nový už áno — nikdy naopak. Plaintext nového tokenu sa vráti práve tu a iba raz. "
                    + "Rotácia platí len pre hashované tokeny: legacy JWT riadok (token_hash null) je 400, "
                    + "lebo jeho čistý text sa nedá znovuvydať. Už revokovaný token je 409, cudzí token je 404.")
    @ApiResponse(responseCode = "201", description = "Nový token vytvorený, starý revokovaný — plaintext vrátený iba raz")
    @ApiResponse(responseCode = "400", description = "Legacy token nie je rotovateľný (chýba token_hash)")
    @ApiResponse(responseCode = "404", description = "Token neexistuje alebo nepatrí tebe")
    @ApiResponse(responseCode = "409", description = "Token je už revokovaný")
    @ApiResponse(responseCode = "401", description = "Neprihlásený volajúci")
    @ApiResponse(responseCode = "403", description = "Volajúci je API token a rotuje iný token, nie sám seba")
    @PostMapping("/{id}/rotate")
    public ResponseEntity<ApiTokenCreatedDTO> rotateToken(
            @Parameter(description = "ID rotovaného tokenu") @PathVariable Long id) {
        // WIKI4AI-197 (REV-2 P0 #6): rotate is allowed, but only in place — a token may
        // rotate itself and nothing else. Ownership was already enforced, which is not
        // the same thing: rotate hands the caller the NEW plaintext, and the replacement
        // inherits the target's scopes. So a read-only token belonging to the same user
        // could rotate that user's admin-scoped token and walk away holding a fresh
        // admin secret. Rotating one's own id is the case rotation exists for — secret
        // hygiene for the credential you are actually carrying.
        currentApiToken().ifPresent(details -> {
            if (!id.equals(details.tokenId())) {
                throw new org.springframework.security.access.AccessDeniedException(
                        "An API token may rotate only its own id (" + details.tokenId() + "); rotating token "
                                + id + " would hand this caller that token's new secret, including scopes it "
                                + "does not currently hold.");
            }
        });

        ApiTokenCreatedDTO rotated = apiTokenService.rotateToken(id, getCurrentUsername());
        return ResponseEntity.status(HttpStatus.CREATED).body(rotated);
    }

    @Operation(summary = "Revokovať API token", description =
            "Soft revokácia: nastaví revoked_at a evictnu validačnú cache, takže ďalší request "
                    + "s týmto tokenom dostane 401 okamžite. Riadok zostáva v DB pre audit. "
                    + "Opakovaná revokácia je 204. Cudzí token je 404. "
                    + "WIKI4AI-153: revokácia je správa tokenov, nie použitie tokenu — w4a_ token "
                    + "bez plného 'admin' scope ju nesmie zavolať ani na vlastné id (403 pred "
                    + "akýmkoľvek lookupom na id, aby odpoveď nemohla sonovať existenciu). "
                    + "Vlastné id môže taký token naďalej rotovať (WIKI4AI-197).")
    @ApiResponse(responseCode = "204", description = "Token revokovaný")
    @ApiResponse(responseCode = "404", description = "Token neexistuje alebo nepatrí tebe")
    @ApiResponse(responseCode = "403", description = "Volajúci je w4a_ token bez plného 'admin' scope — revokácia je operácia relácie alebo admin-scope tokenu (WIKI4AI-153)")
    @ApiResponse(responseCode = "401", description = "Neprihlásený volajúci")
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> revokeToken(
            @Parameter(description = "ID tokenu") @PathVariable Long id) {
        apiTokenService.revokeToken(id, getCurrentUsername());
        return ResponseEntity.noContent().build();
    }
}
