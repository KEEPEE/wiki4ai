package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtUtil;
import com.wiki4ai.dto.TokenCreateRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ApiToken;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.service.ApiTokenService;
import com.wiki4ai.service.AuthService;
import org.junit.jupiter.api.AfterEach;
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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-153: {@code GET /api/v1/tokens} stops leaking the account's credential map
 * to a token caller (the finding was WI 147, result #1614: an agent token carrying
 * plain {@code read}+{@code write} read the whole token inventory — ids, scopes,
 * prefixes, lastUsed, actor bindings — of the human account behind it).
 *
 * <p><b>The rule pinned here</b> (enforced in {@code ApiTokenService}, on top of the
 * existing per-account ownership):
 * <ul>
 *   <li>a <b>human session</b> (any role) and a token carrying the full {@code admin}
 *       scope keep the whole inventory of their own account — the positive controls are
 *       as load-bearing as the refusals, because the card forbids loosening anything;</li>
 *   <li>a token <b>bound to an actor</b> sees only rows bound to that same actor: a row
 *       of a sibling actor of the same owner, of the owner's own unbound use, or a
 *       legacy row is absent from the list and a <b>404</b> per-id — the same
 *       non-confirming answer the API already gives for another account's token;</li>
 *   <li>an <b>unbound token without {@code admin}</b> is refused <b>403</b> on list and
 *       per-id: it has no actor to scope itself to, and a partial inventory would still
 *       be somebody else's credential map;</li>
 *   <li><b>revocation</b> is token management, not token use: every token caller
 *       without the full {@code admin} scope is refused 403 — including on its own id —
 *       before the id is looked up, so the refusal cannot probe which ids exist;</li>
 *   <li>rotation of one's own id is untouched (WIKI4AI-197 REV-2 P0 #6) and pinned as
 *       still working, and the list shape still carries no secret (no plaintext, no
 *       hash).</li>
 * </ul>
 *
 * <p><b>Real tokens, real filter chain</b> — the same annotation set as
 * {@code AdminRoleAgentTokenGuardIntegrationTest} so the suite reuses that Spring
 * context. Every probe token is minted under an <b>ADMIN</b> account, the exact shape
 * of the leak: before this change each 403/404/filtered assertion below answered with
 * the full inventory or a 2xx.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "security.enabled=true")
class TokenInventoryOwnActorIntegrationTest {

    private static final String ADMIN_USER = "w153_admin";
    private static final String AGENT_HANDLE = "w153-agent";
    private static final String OTHER_HANDLE = "w153-other";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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
    private Long actorA;
    private Long actorB;

    // The fixture inventory, all owned by ADMIN_USER.
    private String agentToken;      // bound to actor A, read+write — the probe credential
    private long agentTokenId;
    private String agentToken2;     // bound to actor A, read — a second row of the same actor
    private long agentToken2Id;
    private String siblingToken;    // bound to actor B (a sibling agent of the same owner)
    private long siblingTokenId;
    private String unboundToken;    // read+write, no actor — the owner's ordinary integration rung
    private long unboundTokenId;
    private String adminScopedToken; // unbound, full admin scope
    private long adminScopedTokenId;
    private long legacyRowId;       // a legacy clear-text JWT row (actor null)

    @BeforeEach
    void setUp() {
        cleanState();

        User admin = new User();
        admin.setUsername(ADMIN_USER);
        admin.setEmail(ADMIN_USER + "@test.local");
        admin.setPassword(authService.encodePassword("a-real-password-123"));
        admin.setRole(Role.ADMIN);
        adminId = userRepository.save(admin).getId();

        actorA = saveActor(AGENT_HANDLE);
        actorB = saveActor(OTHER_HANDLE);

        agentToken = issue("w153-probe", List.of("read", "write"), actorA);
        agentTokenId = idOf(agentToken);
        agentToken2 = issue("w153-probe-b", List.of("read"), actorA);
        agentToken2Id = idOf(agentToken2);
        siblingToken = issue("w153-sibling", List.of("read", "write"), actorB);
        siblingTokenId = idOf(siblingToken);
        unboundToken = issue("w153-unbound", List.of("read", "write"), null);
        unboundTokenId = idOf(unboundToken);
        adminScopedToken = issue("w153-admin-scoped", List.of("admin"), null);
        adminScopedTokenId = idOf(adminScopedToken);

        ApiToken legacy = apiTokenRepository.save(ApiToken.builder()
                .user(userRepository.findById(adminId).orElseThrow())
                .name("w153-legacy")
                .tokenValue(jwtUtil.generateInfiniteToken(ADMIN_USER))
                .expiresAt(null)
                .build());
        legacyRowId = legacy.getId();
    }

    @AfterEach
    void cleanUp() {
        cleanState();
    }

    private void cleanState() {
        apiTokenRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM refresh_tokens");
        actorRepository.findByHandle(AGENT_HANDLE).ifPresent(actorRepository::delete);
        actorRepository.findByHandle(OTHER_HANDLE).ifPresent(actorRepository::delete);
        userRepository.findByUsername(ADMIN_USER).ifPresent(userRepository::delete);
        apiTokenService.clearValidationCache();
    }

    private Long saveActor(String handle) {
        Actor actor = Actor.builder()
                .handle(handle)
                .displayName("WIKI4AI-153 test actor")
                .kind(Actor.KIND_AGENT)
                .status(Actor.STATUS_ACTIVE)
                .presenceStatus(Actor.PRESENCE_IDLE)
                .ownerUserId(adminId)
                .capacity(1)
                .build();
        return actorRepository.save(actor).getId();
    }

    /** Mint a real hashed token under the ADMIN account; {@code actorId} null = unbound. */
    private String issue(String name, List<String> scopes, Long actorId) {
        return apiTokenService.createToken(TokenCreateRequestDTO.builder()
                .name(name)
                .scopes(scopes)
                .actorId(actorId)
                .build(), ADMIN_USER).getToken();
    }

    private long idOf(String plaintext) {
        Long id = jdbcTemplate.queryForObject("SELECT id FROM api_tokens WHERE token_hash = ?",
                Long.class, sha256Hex(plaintext));
        assertTrue(id != null, "the token this test issued must have a row");
        return id;
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JDK", impossible);
        }
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }

    private String adminJwt() {
        return jwtUtil.generateToken(ADMIN_USER);
    }

    /** The ids of the tokens a GET /api/v1/tokens response lists. */
    private Set<Long> listedIds(String credential) throws Exception {
        String body = mockMvc.perform(get("/api/v1/tokens")
                        .header("Authorization", bearer(credential)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        List<Long> ids = new ArrayList<>();
        for (JsonNode row : objectMapper.readTree(body)) {
            ids.add(row.get("id").asLong());
        }
        return new HashSet<>(ids);
    }

    // ── the inventory reads ───────────────────────────────────────────────────

    @Test
    @DisplayName("human ADMIN session: 200 with the whole inventory — unchanged")
    void humanSessionSeesWholeInventory() throws Exception {
        Set<Long> ids = listedIds(adminJwt());
        assertTrue(ids.containsAll(Set.of(agentTokenId, agentToken2Id, siblingTokenId,
                        unboundTokenId, adminScopedTokenId, legacyRowId)),
                "the session is the account and sees every row of the account: " + ids);
    }

    @Test
    @DisplayName("agent-bound read+write token: 200 with ONLY the rows of its own actor")
    void agentTokenSeesOnlyOwnActorRows() throws Exception {
        Set<Long> ids = listedIds(agentToken);
        assertEquals(Set.of(agentTokenId, agentToken2Id), ids,
                "the agent sees its actor's two rows and nothing else");
        assertFalse(ids.contains(siblingTokenId), "a sibling actor's row must be invisible");
        assertFalse(ids.contains(unboundTokenId), "the owner's own unbound token must be invisible");
        assertFalse(ids.contains(adminScopedTokenId), "an admin-scope token of the owner must be invisible");
        assertFalse(ids.contains(legacyRowId), "the owner's legacy row must be invisible");
    }

    @Test
    @DisplayName("agent-bound token per-id: own actor 200, foreign rows 404 (existence not confirmed)")
    void agentTokenPerIdScopesToOwnActor() throws Exception {
        mockMvc.perform(get("/api/v1/tokens/" + agentToken2Id)
                        .header("Authorization", bearer(agentToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(agentToken2Id));

        // The 404 wording is the repository's existing non-confirming answer for a token
        // that is not the caller's — the card asked for consistency with it, and it is
        // what keeps the tightened rule from becoming an existence oracle.
        mockMvc.perform(get("/api/v1/tokens/" + siblingTokenId)
                        .header("Authorization", bearer(agentToken)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/tokens/" + unboundTokenId)
                        .header("Authorization", bearer(agentToken)))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/tokens/" + legacyRowId)
                        .header("Authorization", bearer(agentToken)))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("unbound read+write token: 403 on list and per-id — it has no actor to scope to")
    void unboundTokenIsRefusedTheInventory() throws Exception {
        mockMvc.perform(get("/api/v1/tokens")
                        .header("Authorization", bearer(unboundToken)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Forbidden"))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("not bound to an actor")));

        mockMvc.perform(get("/api/v1/tokens/" + unboundTokenId)
                        .header("Authorization", bearer(unboundToken)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("not bound to an actor")));
    }

    @Test
    @DisplayName("unbound admin-scope token: 200 with the whole inventory — the operator's rung stays")
    void adminScopedTokenSeesWholeInventory() throws Exception {
        Set<Long> ids = listedIds(adminScopedToken);
        assertTrue(ids.containsAll(Set.of(agentTokenId, siblingTokenId, unboundTokenId,
                        adminScopedTokenId, legacyRowId)),
                "a full 'admin' scope is the explicit grant and sees the account's rows: " + ids);
    }

    @Test
    @DisplayName("admin:resources on an agent token does NOT open the token family (WIKI4AI-140 boundary)")
    void narrowedAdminScopeDoesNotWidenTokens() throws Exception {
        String narrowed = issue("w153-narrowed", List.of("read", "write", "admin:resources"), actorA);

        // The narrowed token is itself bound to actor A, so its own row is part of the
        // actor-scoped set — what must NOT appear are the rows of other actors, the
        // owner's unbound rows and the admin-scope row.
        Set<Long> ids = listedIds(narrowed);
        assertEquals(Set.of(agentTokenId, agentToken2Id, idOf(narrowed)), ids,
                "admin:resources is a resource-family grant; the token inventory stays actor-scoped");
        assertFalse(ids.contains(siblingTokenId));
        assertFalse(ids.contains(unboundTokenId));
        assertFalse(ids.contains(adminScopedTokenId));
    }

    @Test
    @DisplayName("no credential: 401")
    void unauthenticatedIs401() throws Exception {
        mockMvc.perform(get("/api/v1/tokens"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("the list shape carries no secret: no plaintext, no hash, prefix metadata only")
    void listCarriesNoSecretFields() throws Exception {
        String body = mockMvc.perform(get("/api/v1/tokens")
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertFalse(body.contains("tokenHash"), "the hash must never appear in a read response");
        assertFalse(body.contains("tokenValue"), "the legacy clear-text value must never appear");
        assertFalse(body.contains(agentToken), "a minted plaintext must never come back through a list");
        assertFalse(body.contains(siblingToken), "same for every other minted plaintext");
        assertTrue(body.contains("\"prefix\""), "the display prefix is the intended metadata");
    }

    // ── revocation is management, not use ─────────────────────────────────────

    @Test
    @DisplayName("agent-bound token may not revoke anything: foreign id, own-actor id and own id all 403")
    void agentTokenCannotRevokeAnything() throws Exception {
        mockMvc.perform(delete("/api/v1/tokens/" + siblingTokenId)
                        .header("Authorization", bearer(agentToken)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("cannot revoke API tokens")));

        // Own actor's row and the caller's own row: refused too — the card's rule is that
        // token management belongs to a session or an admin-scope credential. The 403
        // comes before any id lookup, so it cannot be used to probe which ids exist.
        mockMvc.perform(delete("/api/v1/tokens/" + agentToken2Id)
                        .header("Authorization", bearer(agentToken)))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/tokens/" + agentTokenId)
                        .header("Authorization", bearer(agentToken)))
                .andExpect(status().isForbidden());

        // Nothing moved: the rows are live and the credential still authenticates.
        assertNull(jdbcTemplate.queryForObject(
                "SELECT revoked_at FROM api_tokens WHERE id = ?", java.sql.Timestamp.class, siblingTokenId));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT revoked_at FROM api_tokens WHERE id = ?", java.sql.Timestamp.class, agentTokenId));
        mockMvc.perform(get("/api/v1/actors/whoami")
                        .header("Authorization", bearer(agentToken)))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("unbound read+write token may not revoke even its own row: 403")
    void unboundTokenCannotRevokeItsOwnRow() throws Exception {
        mockMvc.perform(delete("/api/v1/tokens/" + unboundTokenId)
                        .header("Authorization", bearer(unboundToken)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("cannot revoke API tokens")));

        assertNull(jdbcTemplate.queryForObject(
                "SELECT revoked_at FROM api_tokens WHERE id = ?", java.sql.Timestamp.class, unboundTokenId));
    }

    @Test
    @DisplayName("positive controls: an admin-scope token and a human session may still revoke")
    void managersMayStillRevoke() throws Exception {
        mockMvc.perform(delete("/api/v1/tokens/" + unboundTokenId)
                        .header("Authorization", bearer(adminScopedToken)))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/v1/tokens/" + adminScopedTokenId)
                        .header("Authorization", bearer(adminJwt())))
                .andExpect(status().isNoContent());
    }

    // ── the untouched neighbour: rotate of one's own id ───────────────────────

    @Test
    @DisplayName("rotate of its own id stays open for an agent token (WIKI4AI-197 policy untouched)")
    void agentTokenMayStillRotateItsOwnId() throws Exception {
        mockMvc.perform(post("/api/v1/tokens/" + agentTokenId + "/rotate")
                        .header("Authorization", bearer(agentToken)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty());
    }
}
