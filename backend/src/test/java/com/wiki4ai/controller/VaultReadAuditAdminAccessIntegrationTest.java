package com.wiki4ai.controller;

import com.wiki4ai.dto.TokenCreateRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.config.JwtUtil;
import com.wiki4ai.service.ApiTokenService;
import com.wiki4ai.service.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDateTime;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-148: the admin overview of {@code vault_read_audit} is readable only by an
 * ADMIN acting through a credential that may carry the role — and the card's trap is
 * tested explicitly: a token carrying a vault grant is refused.
 *
 * <p><b>The matrix the card demands, one test per row.</b>
 * <ol>
 *   <li>human ADMIN session (JWT) → 200;</li>
 *   <li>{@code w4a_} token with {@code read}+{@code write} → 403 — the WIKI4AI-141 rule:
 *       the token belongs to an administrator but acts within its own scopes;</li>
 *   <li>{@code w4a_} token with a {@code vault:read:<id>} grant → 403 — the trap. The
 *       grant buys entry contents, not the log of who read them; the credential that
 *       produced the evidence may not read it;</li>
 *   <li>unbound {@code w4a_} token with the full {@code admin} scope → 200 (agent-bound
 *       tokens cannot be granted {@code admin} at all — {@code ApiTokenService} refuses
 *       that at mint time, which is why the passing token here is unbound);</li>
 *   <li>pagination and the {@code actorId}/{@code entryId} filters behave.</li>
 * </ol>
 *
 * <p><b>Two tests pin the path outside the vault matcher.</b> The endpoint must not live
 * under {@code /api/v1/vault/**}, because {@code VaultScopeAuthorizationManager} admits
 * vault-granted tokens there and first-match-wins would hand them this read before any
 * service gate could speak. A vault-granted token alone cannot distinguish the two
 * layouts (both end in a service-gate 403), so the discriminator is a token with
 * {@code read} but NO vault grant: under the vault matcher it would be refused with the
 * machine-readable code {@code VAULT_SCOPE_REQUIRED}; outside it, the scope ladder lets
 * the GET through and the service gate answers — a 403 with no code. That test is
 * {@link #readTokenWithoutVaultGrantIsRefusedByTheServiceNotTheVaultGate()}.
 *
 * <p>Rows are inserted directly through {@code JdbcTemplate} with explicit
 * {@code created_at} values: the write side ({@code VaultReadAuditService}) is WIKI4AI-264's
 * and already tested there; this class tests the read side, and deterministic timestamps
 * are what make the ordering and paging assertions exact. The H2 test schema is built
 * from the entities, which carry plain id columns without foreign keys, so audit rows may
 * name fixture ids directly.
 *
 * <p>Shares the cached Spring context with {@code VaultAgentScopeIntegrationTest} and
 * {@code AdminResourcesScopeIntegrationTest} (same annotation set); every fixture name is
 * unique to this class and cleanup is row-level, not {@code @DirtiesContext} — the shared
 * H2 "testdb" must survive.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "security.enabled=true")
class VaultReadAuditAdminAccessIntegrationTest {

    private static final String ADMIN = "v148_admin";
    private static final String PLAIN = "v148_plain";
    private static final String AGENT_HANDLE = "v148-agent";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ApiTokenRepository apiTokenRepository;

    @Autowired
    private ApiTokenService apiTokenService;

    @Autowired
    private AuthService authService;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ActorRepository actorRepository;

    private Long adminId;
    private Long plainId;
    private Long agentActorId;

    @BeforeEach
    void setUp() {
        cleanState();

        User admin = new User();
        admin.setUsername(ADMIN);
        admin.setEmail(ADMIN + "@test.local");
        admin.setPassword(authService.encodePassword("a-real-password-123"));
        admin.setRole(Role.ADMIN);
        adminId = userRepository.save(admin).getId();

        User plain = new User();
        plain.setUsername(PLAIN);
        plain.setEmail(PLAIN + "@test.local");
        plain.setPassword(authService.encodePassword("a-real-password-123"));
        plain.setRole(Role.USER);
        plainId = userRepository.save(plain).getId();

        Actor agent = Actor.builder()
                .handle(AGENT_HANDLE)
                .displayName("WIKI4AI-148 test agent")
                .kind(Actor.KIND_AGENT)
                .status(Actor.STATUS_ACTIVE)
                .presenceStatus(Actor.PRESENCE_IDLE)
                .ownerUserId(adminId)
                .capacity(1)
                .build();
        agentActorId = actorRepository.save(agent).getId();
    }

    @org.junit.jupiter.api.AfterEach
    void cleanUp() {
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM vault_read_audit");
        apiTokenRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM refresh_tokens");
        actorRepository.findByHandle(AGENT_HANDLE).ifPresent(actorRepository::delete);
        userRepository.findByUsername(ADMIN).ifPresent(userRepository::delete);
        userRepository.findByUsername(PLAIN).ifPresent(userRepository::delete);
        apiTokenService.clearValidationCache();
    }

    /** One audit row with an explicit timestamp — the ordering assertions need it exact. */
    private long insertAudit(Long actorId, Long tokenId, Long userId, Long entryId,
                             String operation, boolean granted, Boolean sensitive,
                             LocalDateTime createdAt) {
        jdbcTemplate.update("INSERT INTO vault_read_audit "
                        + "(actor_id, token_id, user_id, entry_id, operation, granted, sensitive, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                actorId, tokenId, userId, entryId, operation, granted, sensitive, createdAt);
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM vault_read_audit WHERE created_at = ? AND operation = ?",
                Long.class, createdAt, operation);
        return id;
    }

    /** Mint a real hashed, actor-bound token (an agent credential) and return its plaintext. */
    private String issueAgentToken(String name, List<String> scopes) {
        return apiTokenService.createToken(TokenCreateRequestDTO.builder()
                .name(name)
                .scopes(scopes)
                .actorId(agentActorId)
                .build(), ADMIN).getToken();
    }

    /** A real hashed token owned by the admin user and bound to no actor. */
    private String issueUnboundToken(String name, List<String> scopes) {
        return apiTokenService.createToken(TokenCreateRequestDTO.builder()
                .name(name)
                .scopes(scopes)
                .build(), ADMIN).getToken();
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }

    private String adminJwt() {
        return jwtUtil.generateToken(ADMIN);
    }

    // ── AC 1 + 4: the two credentials the card allows ─────────────────────────

    @Test
    @DisplayName("a human ADMIN session reads the audit: 200 with metadata-only rows")
    void humanAdminSessionReadsTheAudit() throws Exception {
        insertAudit(agentActorId, null, adminId, 4711L, "detail", true, Boolean.TRUE,
                LocalDateTime.of(2026, 1, 10, 12, 0, 0));

        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].actorId").value(agentActorId))
                .andExpect(jsonPath("$.content[0].userId").value(adminId))
                .andExpect(jsonPath("$.content[0].entryId").value(4711L))
                .andExpect(jsonPath("$.content[0].operation").value("detail"))
                .andExpect(jsonPath("$.content[0].granted").value(true))
                .andExpect(jsonPath("$.content[0].sensitive").value(true))
                .andExpect(jsonPath("$.content[0].createdAtUtc").exists())
                // The DTO is metadata only — nothing secret-shaped travels through it.
                .andExpect(jsonPath("$.content[0].passwordEncrypted").doesNotExist())
                .andExpect(jsonPath("$.content[0].title").doesNotExist())
                .andExpect(jsonPath("$.content[0].iv").doesNotExist());
    }

    @Test
    @DisplayName("an unbound token with the full 'admin' scope reads the audit: 200")
    void adminScopeTokenReadsTheAudit() throws Exception {
        insertAudit(agentActorId, null, adminId, 4711L, "list", true, null,
                LocalDateTime.of(2026, 1, 10, 12, 0, 0));
        String token = issueUnboundToken("v148-admin-scope", List.of("admin"));

        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    // ── AC 2 + 3: the credentials the card refuses, incl. the vault-grant trap ─

    @Test
    @DisplayName("a read+write token belonging to an administrator is refused: 403")
    void readWriteTokenIsRefused() throws Exception {
        insertAudit(agentActorId, null, adminId, 4711L, "detail", true, Boolean.FALSE,
                LocalDateTime.of(2026, 1, 10, 12, 0, 0));
        String token = issueAgentToken("v148-read-write", List.of("read", "write"));

        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message", containsString("vault read audit")));
    }

    @Test
    @DisplayName("TRAP: a token carrying a vault grant is refused — the grant reads entries, not the log")
    void vaultGrantedTokenIsRefused() throws Exception {
        insertAudit(agentActorId, null, adminId, 4711L, "detail", true, Boolean.TRUE,
                LocalDateTime.of(2026, 1, 10, 12, 0, 0));
        // Exactly the grant shape WIKI4AI-264 introduced for agent vault reads. It buys
        // entry 4711's contents through the vault endpoints — and nothing here.
        String token = issueAgentToken("v148-vault-grant", List.of("read", "vault:read:4711"));

        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message", containsString("vault read audit")));
    }

    @Test
    @DisplayName("a read token WITHOUT a vault grant is refused by the service, not the vault gate — the path is outside /api/v1/vault/**")
    void readTokenWithoutVaultGrantIsRefusedByTheServiceNotTheVaultGate() throws Exception {
        // The discriminator for the path choice. Under the vault matcher this token
        // (no vault grant) would be refused by VaultScopeAuthorizationManager with the
        // machine-readable code VAULT_SCOPE_REQUIRED. It is not: the scope ladder lets
        // the GET through and the service gate answers — 403 with no code. The endpoint
        // therefore does NOT live under the vault matcher, as the card demands.
        String token = issueAgentToken("v148-no-vault-grant", List.of("read"));

        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .header("Authorization", bearer(token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").doesNotExist())
                .andExpect(jsonPath("$.message", containsString("vault read audit")));
    }

    @Test
    @DisplayName("a signed-in non-admin human is refused: 403")
    void plainHumanSessionIsRefused() throws Exception {
        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .header("Authorization", bearer(jwtUtil.generateToken(PLAIN))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message", containsString("vault read audit")));
    }

    @Test
    @DisplayName("unauthenticated: 401 before any gate speaks")
    void unauthenticatedIs401() throws Exception {
        mockMvc.perform(get("/api/v1/vault-read-audit"))
                .andExpect(status().isUnauthorized());
    }

    // ── AC 5: pagination and filters ──────────────────────────────────────────

    @Test
    @DisplayName("pages are newest-first with a deterministic id tie-break; size is clamped to 1..100")
    void pagination() throws Exception {
        LocalDateTime base = LocalDateTime.of(2026, 1, 10, 12, 0, 0);
        long[] ids = new long[5];
        for (int i = 0; i < 5; i++) {
            ids[i] = insertAudit(agentActorId, null, adminId, null, "list", true, null,
                    base.plusMinutes(i));
        }

        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .param("size", "2").param("page", "0")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[0].id").value(ids[4]))
                .andExpect(jsonPath("$.content[1].id").value(ids[3]))
                .andExpect(jsonPath("$.totalElements").value(5))
                .andExpect(jsonPath("$.totalPages").value(3));

        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .param("size", "2").param("page", "1")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(jsonPath("$.content[0].id").value(ids[2]))
                .andExpect(jsonPath("$.content[1].id").value(ids[1]));

        // The comments-read clamping (WIKI4AI-151): loud, not unbounded, not zero.
        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .param("size", "5000")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(jsonPath("$.size").value(100));
        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .param("size", "-4")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(jsonPath("$.size").value(1));
    }

    @Test
    @DisplayName("filters actorId, entryId, granted and operation — alone and combined — answer the two forensic questions")
    void filters() throws Exception {
        LocalDateTime base = LocalDateTime.of(2026, 1, 10, 12, 0, 0);
        long otherActor = 999001L; // no fixture actor needed: the H2 schema carries plain ids
        // (A, entry 1, detail, served) · (A, entry 2, list, probe) · (other, entry 1, search, served)
        insertAudit(agentActorId, null, adminId, 4711L, "detail", true, Boolean.FALSE, base);
        insertAudit(agentActorId, null, adminId, 4712L, "list", false, null, base.plusMinutes(1));
        insertAudit(otherActor, null, adminId, 4711L, "search", true, Boolean.TRUE, base.plusMinutes(2));

        mockMvc.perform(get("/api/v1/vault-read-audit").param("actorId", String.valueOf(agentActorId))
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(jsonPath("$.totalElements").value(2));

        mockMvc.perform(get("/api/v1/vault-read-audit").param("entryId", "4711")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(jsonPath("$.totalElements").value(2));

        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .param("actorId", String.valueOf(agentActorId)).param("entryId", "4711")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].operation").value("detail"));

        // The probe/delivery split the forensic log exists to keep separate.
        mockMvc.perform(get("/api/v1/vault-read-audit").param("granted", "false")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].operation").value("list"));

        mockMvc.perform(get("/api/v1/vault-read-audit").param("operation", "search")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].actorId").value(otherActor));

        // Combined: this actor's refused probes.
        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .param("actorId", String.valueOf(agentActorId)).param("granted", "false")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].entryId").value(4712));
    }

    @Test
    @DisplayName("a filter outside its vocabulary is a loud 400, not an empty page")
    void badFilterValuesAre400() throws Exception {
        mockMvc.perform(get("/api/v1/vault-read-audit").param("granted", "maybe")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("granted")));

        mockMvc.perform(get("/api/v1/vault-read-audit").param("operation", "bogus")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("detail")));
    }

    @Test
    @DisplayName("an empty audit is a 200 with an empty page, not a 404")
    void emptyAuditIsAnEmptyPage() throws Exception {
        mockMvc.perform(get("/api/v1/vault-read-audit")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0))
                .andExpect(jsonPath("$.totalElements").value(0));
    }
}
