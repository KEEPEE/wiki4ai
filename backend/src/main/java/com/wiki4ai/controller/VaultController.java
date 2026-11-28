package com.wiki4ai.controller;

import com.wiki4ai.config.JwtAuthenticationFilter;
import com.wiki4ai.dto.EncryptedVaultEntryDTO;
import com.wiki4ai.dto.SetMasterPasswordRequestDTO;
import com.wiki4ai.dto.VaultSaltResponseDTO;
import com.wiki4ai.dto.VerifyMasterPasswordRequestDTO;
import com.wiki4ai.dto.VaultEntryImportDTO;
import com.wiki4ai.dto.VaultEntryRequestDTO;
import com.wiki4ai.dto.VaultEntryResponseDTO;
import com.wiki4ai.exception.VaultScopeRequiredException;
import com.wiki4ai.model.User;
import com.wiki4ai.model.VaultReadAudit;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.service.VaultImportService;
import com.wiki4ai.service.VaultMasterPasswordService;
import com.wiki4ai.service.VaultReadAuditService;
import com.wiki4ai.service.VaultScopes;
import com.wiki4ai.service.VaultService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * REST Controller for Vault entry CRUD operations.
 * All endpoints require JWT authentication and enforce ownership-based access control.
 *
 * <p><b>WIKI4AI-264 — the vault is default-deny for an API token.</b> Ownership by
 * username is not enough, because every agent token is bound to the same user as its
 * owner's session: on 2026-11-24 an agent token read the entry holding the host's
 * SSH/sudo password through this controller and logged in over SSH. Two halves close it.
 * {@code VaultScopeAuthorizationManager} (registered on {@code /api/v1/vault/**} in
 * {@code SecurityConfig}) refuses a {@code w4a_} token that carries no vault grant at
 * all, and this class enforces the fine half: a token that carries a grant sees only the
 * entries the grant names — lists, searches and exports are filtered to the granted
 * entries (an out-of-scope entry is not even listed by title), and a detail read of an
 * entry outside the grant is refused with 403 and the code {@code VAULT_SCOPE_REQUIRED}.
 * Every read by an API token — served or refused — is written to {@code vault_read_audit}
 * (V50). A human session (JWT) is filtered by nothing and audited nowhere: it is the
 * owner's own vault.
 */
@RestController
@RequestMapping("/api/v1/vault")
@RequiredArgsConstructor
@Slf4j
@Tag(name = "Vault", description = "API pre správu šifrovaných vault entries (heslá, tokeny)")
public class VaultController {

    private final VaultService vaultService;
    private final UserRepository userRepository;
    private final VaultMasterPasswordService masterPasswordService;
    private final VaultImportService importService;
    private final VaultReadAuditService readAuditService;

    /**
     * Get the current authenticated user ID from SecurityContext.
     */
    private Long getCurrentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getName() == null) {
            throw new AccessDeniedException("Authentication required");
        }

        String username = auth.getName();
        return userRepository.findByUsername(username)
                .map(u -> u.getId())
                .orElseThrow(() -> new AccessDeniedException("User not found"));
    }

    /**
     * Get the current authenticated User entity from SecurityContext.
     */
    private User getCurrentUser() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getName() == null) {
            throw new AccessDeniedException("Authentication required");
        }

        String username = auth.getName();
        return userRepository.findByUsername(username)
                .orElseThrow(() -> new AccessDeniedException("User not found"));
    }

    /**
     * The API-token details of this request, when it authenticated with a hashed
     * {@code w4a_} token; empty for a human session. The same question the
     * authorization gate asks (WIKI4AI-197, REV-2 P0 #6), asked here for the fine half
     * of the vault rule: only a credential can be out of scope.
     */
    private Optional<JwtAuthenticationFilter.ApiTokenAuthenticationDetails> currentApiToken() {
        return JwtAuthenticationFilter.ApiTokenAuthenticationDetails.from(
                SecurityContextHolder.getContext().getAuthentication());
    }

    /**
     * WIKI4AI-264: narrow a collection read (list / search / export) to the entries the
     * token's grants cover, and audit what it is served. A human session passes through
     * untouched — no filter, no audit row.
     *
     * <p>The filter runs on the loaded DTOs rather than in a query: the grant is a small
     * set of ids and prefixes held in the credential, the vault of one user is bounded
     * by what that human owns, and a SQL translation of the grant grammar would put a
     * second copy of {@link VaultScopes} where it can drift — the 197 lesson again.
     * An out-of-scope entry is absent from the response entirely, title and metadata
     * included: the card's AC is explicit that the list must not leak even titles.
     */
    private List<VaultEntryResponseDTO> scopeAndAuditCollection(
            Optional<JwtAuthenticationFilter.ApiTokenAuthenticationDetails> apiToken,
            Long userId,
            String operation,
            List<VaultEntryResponseDTO> entries) {
        if (apiToken.isEmpty()) {
            return entries;
        }
        var details = apiToken.get();
        VaultScopes grants = VaultScopes.from(details.scopes());
        List<VaultEntryResponseDTO> served = entries.stream()
                .filter(entry -> grants.grantsEntry(entry.getId(), entry.getGroupPath()))
                .toList();
        readAuditService.recordCollection(details.actorId(), details.tokenId(), userId, operation,
                served.stream()
                        .map(entry -> new VaultReadAuditService.ReadTarget(
                                entry.getId(), entry.getSensitive()))
                        .toList());
        return served;
    }

    @Operation(summary = "Vytvoriť novú vault entry", description = "Vytvorí novú šifrovanú vault entry pre prihláseného používateľa. Agentský token (w4a_) na to potrebuje scope vault:write.")
    @ApiResponse(responseCode = "201", description = "Entry úspešne vytvorená")
    @ApiResponse(responseCode = "400", description = "Neplatný vstup (chýbajúce povinné polia)")
    @PostMapping("/entries")
    public ResponseEntity<VaultEntryResponseDTO> createEntry(@RequestBody VaultEntryRequestDTO dto) {
        Long userId = getCurrentUserId();
        currentApiToken().ifPresent(d -> log.info("vault write by API token: actor={} token={} operation=create",
                d.actorId(), d.tokenId()));
        VaultEntryResponseDTO created = vaultService.createEntry(userId, dto);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @Operation(summary = "Zoznam všetkých entries pre používateľa", description = "Vráti všetky šifrované vault entry pre prihláseného používateľa. Agentský token (w4a_) bez vault grantu sem nedosiahne (403 VAULT_SCOPE_REQUIRED, SecurityConfig); token s grantom dostane len entries, ktoré jeho grant menuje — bez názvov ostatných.")
    @ApiResponse(responseCode = "200", description = "Zoznam entries úspešne načítaný")
    @ApiResponse(responseCode = "403", description = "VAULT_SCOPE_REQUIRED — token bez vault grantu")
    @GetMapping("/entries")
    public ResponseEntity<List<VaultEntryResponseDTO>> getEntries() {
        Long userId = getCurrentUserId();
        List<VaultEntryResponseDTO> entries = vaultService.getEntriesByUser(userId);
        entries = scopeAndAuditCollection(currentApiToken(), userId,
                VaultReadAudit.OPERATION_LIST, entries);
        return ResponseEntity.ok(entries);
    }

    @Operation(summary = "Detail entry podľa ID", description = "Vráti detail špecifickej vault entry. Vyžaduje vlastníctvo entry; agentský token (w4a_) musí mať entry explicitne v grante (vault:read:<id> alebo vault:group:<path>), inak 403 VAULT_SCOPE_REQUIRED — a čítanie aj pokus sa píšu do auditu.")
    @ApiResponse(responseCode = "200", description = "Entry úspešne načítaná")
    @ApiResponse(responseCode = "403", description = "Entry nepatrí prihlásenému používateľovi, alebo VAULT_SCOPE_REQUIRED — entry mimo grant tokena")
    @ApiResponse(responseCode = "404", description = "Entry nebol nájdená")
    @GetMapping("/entries/{id}")
    public ResponseEntity<VaultEntryResponseDTO> getEntry(
            @Parameter(description = "ID vault entry") @PathVariable Long id) {
        Long userId = getCurrentUserId();
        VaultEntryResponseDTO entry = vaultService.getEntryById(id, userId);

        Optional<JwtAuthenticationFilter.ApiTokenAuthenticationDetails> apiToken = currentApiToken();
        if (apiToken.isPresent()) {
            var details = apiToken.get();
            VaultScopes grants = VaultScopes.from(details.scopes());
            if (!grants.grantsEntry(id, entry.getGroupPath())) {
                // The probe is audited before the refusal is thrown: the incident this
                // card closes is exactly an agent walking entry ids, and the log has to
                // show the walk, not only the doors that opened.
                readAuditService.recordDetail(details.actorId(), details.tokenId(), userId,
                        id, false, null);
                throw new VaultScopeRequiredException(
                        VaultScopes.VAULT_SCOPE_REQUIRED + ": entry " + id
                                + " is not covered by this token's vault grant. A human must issue a"
                                + " token naming it ('" + VaultScopes.VAULT_READ_PREFIX + id
                                + "') or a group covering it ('" + VaultScopes.VAULT_GROUP_PREFIX
                                + "<groupPath>').");
            }
            readAuditService.recordDetail(details.actorId(), details.tokenId(), userId,
                    id, true, entry.getSensitive());
        }
        return ResponseEntity.ok(entry);
    }

    @Operation(summary = "Upraviť existujúcu entry", description = "Aktualizuje existujúcu vault entry. Vyžaduje vlastníctvo entry. Agentský token (w4a_) potrebuje scope vault:write a entry musí byť v jeho vault grante (aktuálny aj nový group_path).")
    @ApiResponse(responseCode = "200", description = "Entry úspešne aktualizovaná")
    @ApiResponse(responseCode = "403", description = "Entry nepatrí prihlásenému používateľovi")
    @ApiResponse(responseCode = "404", description = "Entry nebol nájdená")
    @PutMapping("/entries/{id}")
    public ResponseEntity<VaultEntryResponseDTO> updateEntry(
            @Parameter(description = "ID vault entry") @PathVariable Long id,
            @RequestBody VaultEntryRequestDTO dto) {
        Long userId = getCurrentUserId();
        Optional<JwtAuthenticationFilter.ApiTokenAuthenticationDetails> apiToken = currentApiToken();
        if (apiToken.isPresent()) {
            // vault:write opened the door; which entries it may change is the read grant:
            // the entry's current folder and the folder the request puts it in must both be
            // covered, so a token cannot overwrite an entry it cannot read, nor carry one
            // out of the folders it was given.
            var details = apiToken.get();
            VaultScopes grants = VaultScopes.from(details.scopes());
            VaultEntryResponseDTO existing = vaultService.getEntryById(id, userId);
            if (!grants.grantsEntry(id, existing.getGroupPath()) || !grants.grantsEntry(id, dto.getGroupPath())) {
                log.warn("vault write refused: actor={} token={} entry={}", details.actorId(), details.tokenId(), id);
                throw new VaultScopeRequiredException(
                        VaultScopes.VAULT_SCOPE_REQUIRED + ": entry " + id
                                + " (or the folder it would move to) is not covered by this token's vault grant. "
                                + "A token may update only entries it may read ('" + VaultScopes.VAULT_READ_PREFIX
                                + id + "' or '" + VaultScopes.VAULT_GROUP_PREFIX + "<groupPath>').");
            }
            log.info("vault write by API token: actor={} token={} operation=update entry={}", details.actorId(), details.tokenId(), id);
        }
        VaultEntryResponseDTO updated = vaultService.updateEntry(id, userId, dto);
        return ResponseEntity.ok(updated);
    }

    @Operation(summary = "Zmazať entry", description = "Vymaže vault entry. Vyžaduje vlastníctvo entry.")
    @ApiResponse(responseCode = "204", description = "Entry úspešne vymazaná")
    @ApiResponse(responseCode = "403", description = "Entry nepatrí prihlásenému používateľovi")
    @ApiResponse(responseCode = "404", description = "Entry nebol nájdená")
    @DeleteMapping("/entries/{id}")
    public ResponseEntity<Void> deleteEntry(
            @Parameter(description = "ID vault entry") @PathVariable Long id) {
        Long userId = getCurrentUserId();
        vaultService.deleteEntry(id, userId);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Vyhľadať entries", description = "Hľadanie vault entries podľa title a URL. Voliteľný filter podľa group_path prefixu. Agentský token (w4a_) vidí len entries vo svojom grante (403 VAULT_SCOPE_REQUIRED bez grantu).")
    @ApiResponse(responseCode = "200", description = "Výsledky vyhľadávania")
    @ApiResponse(responseCode = "403", description = "VAULT_SCOPE_REQUIRED — token bez vault grantu")
    @GetMapping("/search")
    public ResponseEntity<List<VaultEntryResponseDTO>> searchEntries(
            @Parameter(description = "Hľadaný text (title alebo URL)") @RequestParam String q,
            @Parameter(description = "Filter podľa group_path prefixu") @RequestParam(required = false) String groupPath) {
        Long userId = getCurrentUserId();
        List<VaultEntryResponseDTO> results = vaultService.searchEntries(userId, q, groupPath);
        results = scopeAndAuditCollection(currentApiToken(), userId,
                VaultReadAudit.OPERATION_SEARCH, results);
        return ResponseEntity.ok(results);
    }

    @Operation(summary = "Skontrolovať stav master password", description = "Vráti informáciu či má používateľ nastavené master password pre vault. Pre agentský token (w4a_) dostupné len s vault grantom — bez neho 403 VAULT_SCOPE_REQUIRED.")
    @ApiResponse(responseCode = "200", description = "Stav master password")
    @ApiResponse(responseCode = "403", description = "VAULT_SCOPE_REQUIRED — token bez vault grantu")
    @GetMapping("/master-password/status")
    public ResponseEntity<Boolean> getMasterPasswordStatus() {
        User user = getCurrentUser();
        boolean isSet = masterPasswordService.isPasswordSet(user.getVaultMasterPasswordHash());
        return ResponseEntity.ok(isSet);
    }

    @Operation(summary = "Nastaviť master password", description = "Uloží hash master password a šifrovací salt pre používateľa. Hash aj derivácia kľúča prebiehajú na klientovi (PBKDF2). Po v2 initu sa master password nastavuje cez vault v2 — toto vráti 409.")
    @ApiResponse(responseCode = "200", description = "Master password nastavené")
    @ApiResponse(responseCode = "409", description = "Vault je pod správou kľúčovej hierarchie v2; resetovanie by osirotilo entries")
    @PostMapping("/master-password/set")
    public ResponseEntity<Void> setMasterPassword(@RequestBody SetMasterPasswordRequestDTO request) {
        User user = getCurrentUser();

        // WIKI4AI-197 (D1): this endpoint overwrites the verifier AND the encryption
        // salt, unconditionally, because that is what a first-time setup needs. Once a
        // v2 wrapped key exists the salt it was built from is no longer ours to change:
        // re-deriving from a new salt leaves the wrapped DEK unrecoverable and every
        // entry in the vault with it.
        //
        // Refusing is the whole fix. Deleting the old verifier instead would read as
        // "no master password set" to the current frontend, which sends the user to
        // the setup screen and lands them right back here.
        if (user.getVaultV2WrappedKey() != null
                || masterPasswordService.isV2Managed(user.getVaultMasterPasswordHash())) {
            throw new IllegalArgumentException(
                    "Vault master password is managed by vault crypto v2; "
                            + "change it from the v2 vault screen, which re-wraps the key");
        }

        String hash = masterPasswordService.hashPassword(request.getMasterPasswordHash());
        user.setVaultMasterPasswordHash(hash);
        if (request.getSalt() != null && !request.getSalt().isBlank()) {
            user.setVaultSalt(request.getSalt());
        }
        userRepository.save(user);
        return ResponseEntity.ok().build();
    }

    @Operation(summary = "Získať vault encryption salt", description = "Vráti Base64 salt použitý na odvodenie šifrovacieho kľúča vaultu. Salt nie je tajný údaj - slúži len na PBKDF2 deriváciu, nie na autentifikáciu.")
    @ApiResponse(responseCode = "200", description = "Salt nájdený")
    @ApiResponse(responseCode = "403", description = "VAULT_SCOPE_REQUIRED — token bez vault grantu")
    @ApiResponse(responseCode = "404", description = "Salt nie je nastavený (vault ešte nebol nastavený, alebo predchádza tejto funkcii)")
    @GetMapping("/master-password/salt")
    public ResponseEntity<VaultSaltResponseDTO> getVaultSalt() {
        User user = getCurrentUser();
        if (user.getVaultSalt() == null || user.getVaultSalt().isBlank()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(VaultSaltResponseDTO.builder().salt(user.getVaultSalt()).build());
    }

    @Operation(summary = "Overiť master password", description = "Overí či je zadaný hash správny pre používateľa.")
    @ApiResponse(responseCode = "200", description = "Master password je správne")
    @ApiResponse(responseCode = "401", description = "Master password je nesprávne")
    @PostMapping("/master-password/verify")
    public ResponseEntity<Void> verifyMasterPassword(@RequestBody VerifyMasterPasswordRequestDTO request) {
        User user = getCurrentUser();

        if (!masterPasswordService.verifyPassword(request.getMasterPasswordHash(), user.getVaultMasterPasswordHash())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        return ResponseEntity.ok().build();
    }

    @Operation(summary = "Import entries z KDBX súboru", description = "Načíta a dešifruje KDBX súbor, vráti entries ako JSON pre ďalší import do vaultu.")
    @ApiResponse(responseCode = "200", description = "Entries úspešne importované")
    @ApiResponse(responseCode = "400", description = "Neplatný súbor alebo heslo")
    @PostMapping("/import/kdbx")
    public ResponseEntity<List<VaultEntryImportDTO>> importFromKdbx(
            @Parameter(description = "KDBX súbor na import") @RequestParam("file") MultipartFile file,
            @Parameter(description = "Heslo pre KDBX súbor") @RequestParam("password") String password) {

        if (file.isEmpty()) {
            throw new IllegalArgumentException("Invalid file format: no file provided");
        }

        try {
            List<VaultEntryImportDTO> entries = importService.importFromKdbx(file.getInputStream(), password);
            return ResponseEntity.ok(entries);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            // WIKI4AI-197 (REV-2 P0 #10): the reason is not the caller's to be told.
            // "Invalid file format" is the whole answer a client can act on — re-read the
            // file, pick another one. What follows the colon used to be the library's own
            // words, and this is the endpoint that receives a vault file and a vault
            // password: a parser complaining about a block it could not decrypt can quote
            // bytes it was working with, and a message that quotes bytes from a secret
            // store has now leaked something on its way to a 400 body.
            //
            // The phrase "Invalid file format" is load-bearing beyond the wording:
            // GlobalExceptionHandler maps an IllegalArgumentException whose message
            // contains it to 400, while the same exception without it becomes 409. The
            // prefix stays; the appended detail goes.
            throw new IllegalArgumentException("Invalid file format");
        } catch (Exception e) {
            // Defense in depth: the KDBX parsing library can throw unchecked exceptions
            // (e.g. on a truncated or non-KDBX file) that VaultImportService doesn't
            // wrap. Surface those as a 400 instead of a raw 500.
            //
            // Logged rather than echoed: an operator still needs to know whether the file
            // was truncated, encrypted with a different KDF, or not a KDBX at all, and
            // that is a question for the server log, not for the response body.
            log.warn("KDBX import rejected an upload: {}", e.getClass().getName(), e);
            throw new IllegalArgumentException("Invalid file format");
        }
    }

    @Operation(summary = "Export entries do CSV/JSON", description = "Vráti všetky šifrované vault entry pre prihláseného používateľa. Backend vracia encrypted blobs, frontend dešifruje a formátuje. Agentský token (w4a_) exportuje len entries vo svojom grante (403 VAULT_SCOPE_REQUIRED bez grantu) a export sa píše do auditu.")
    @ApiResponse(responseCode = "200", description = "Encrypted entries na export")
    @ApiResponse(responseCode = "403", description = "VAULT_SCOPE_REQUIRED — token bez vault grantu")
    @GetMapping("/export")
    public ResponseEntity<List<VaultEntryResponseDTO>> exportEntries(
            @Parameter(description = "Formát exportu (csv alebo json) - backend vracia vždy JSON encrypted data, frontend formátuje")
            @RequestParam(required = false, defaultValue = "json") String format) {
        Long userId = getCurrentUserId();
        List<VaultEntryResponseDTO> entries = vaultService.getEntriesByUser(userId);
        entries = scopeAndAuditCollection(currentApiToken(), userId,
                VaultReadAudit.OPERATION_EXPORT, entries);
        return ResponseEntity.ok(entries);
    }
}
