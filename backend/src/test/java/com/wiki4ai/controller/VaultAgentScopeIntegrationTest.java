package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.TokenCreateRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.VaultEntry;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.VaultEntryRepository;
import com.wiki4ai.config.JwtUtil;
import com.wiki4ai.service.ApiTokenService;
import com.wiki4ai.service.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-264 (P0): an agent token ({@code w4a_}, actor-bound) must not hold the whole
 * vault.
 *
 * <p><b>The incident these tests are written against.</b> On 2026-11-24 actor 5 used its
 * token to read the vault entry holding the host's SSH/sudo password through
 * {@code GET /api/v1/vault/entries/{id}} and logged in over SSH. Every vault endpoint
 * asked "which user owns this vault?" — and every agent token is bound to the same user
 * as its owner's session, so the answer was always yes. The tests below are the card's
 * acceptance criteria, one per test:
 * <ol>
 *   <li>a token without a vault grant is refused on detail, list, search and export —
 *       and on the auxiliary GETs and every write — with 403 and the code
 *       {@code VAULT_SCOPE_REQUIRED};</li>
 *   <li>a {@code vault:read:<id>} grant reads exactly that entry: 200 for it, 403 for
 *       the others, and the list carries only the granted entry — not even the titles of
 *       the rest;</li>
 *   <li>a human session (JWT) is untouched — same results as before, and no audit rows;</li>
 *   <li>an agent cannot read an entry holding another actor's token without a grant;</li>
 *   <li>every agent read — served or refused — lands in {@code vault_read_audit} with
 *       actor, entry and time.</li>
 * </ol>
 *
 * <p><b>Why a full {@code @SpringBootTest} with the real filter chain.</b> The rule lives
 * in {@code SecurityConfig} (a matcher in front of the scope ladder) and in the
 * controller's view of <i>who</i> is asking ({@code ApiTokenAuthenticationDetails}). A
 * {@code @WebMvcTest} with security excluded would test neither. This class therefore
 * issues real hashed tokens through {@code ApiTokenService} and calls the real endpoints
 * with them, exactly as {@code ApiTokenMintingRestrictionIntegrationTest} does — and
 * shares that class's context (same annotation set) so the suite does not grow a ninth
 * Spring context.
 *
 * <p><b>No real secrets anywhere.</b> Entries are built with literal fake bytes; the
 * "another actor's token" entry holds a made-up {@code w4a_}-shaped string. Nothing here
 * reads, prints or copies a real credential.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "security.enabled=true")
class VaultAgentScopeIntegrationTest {

    private static final String OWNER = "vault264_owner";
    private static final String AGENT_HANDLE = "vault264-agent";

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
    private VaultEntryRepository vaultEntryRepository;

    @Autowired
    private ActorRepository actorRepository;

    private Long ownerId;
    private Long agentActorId;

    /**
     * Row-level cleanup (children before parents), same reasoning as
     * ApiTokenMintingRestrictionIntegrationTest: the H2 "testdb" is shared by name
     * across the JVM and {@code @DirtiesContext} would drop the schema other classes
     * are reading. Names are unique to this class so the shared context stays shared.
     */
    @BeforeEach
    void setUp() {
        cleanState();

        User owner = new User();
        owner.setUsername(OWNER);
        owner.setEmail(OWNER + "@test.local");
        owner.setPassword(authService.encodePassword("a-real-password-123"));
        owner.setRole(Role.USER);
        ownerId = userRepository.save(owner).getId();

        Actor agent = Actor.builder()
                .handle(AGENT_HANDLE)
                .displayName("WIKI4AI-264 test agent")
                .kind(Actor.KIND_AGENT)
                .status(Actor.STATUS_ACTIVE)
                .presenceStatus(Actor.PRESENCE_IDLE)
                .ownerUserId(ownerId)
                .capacity(1)
                .build();
        agentActorId = actorRepository.save(agent).getId();
    }

    /**
     * Row-level cleanup, not {@code @DirtiesContext}: the H2 "testdb" is shared by name
     * across the whole JVM, so closing this context would drop the schema every other
     * class is still using. Names are unique to this class so the shared context stays
     * shared.
     */
    @org.junit.jupiter.api.AfterEach
    void cleanUp() {
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM vault_read_audit");
        vaultEntryRepository.deleteAll();
        apiTokenRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM refresh_tokens");
        actorRepository.findByHandle(AGENT_HANDLE).ifPresent(actorRepository::delete);
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);
        apiTokenService.clearValidationCache();
    }

    /** A vault entry with literal fake ciphertext — the server never decrypts anything. */
    private long saveEntry(String title, String groupPath, boolean sensitive) {
        VaultEntry entry = VaultEntry.builder()
                .userId(ownerId)
                .title(title)
                .passwordEncrypted("fake-ciphertext-bytes".getBytes(StandardCharsets.UTF_8))
                .iv(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12})
                .groupPath(groupPath)
                .sensitive(sensitive)
                .build();
        return vaultEntryRepository.save(entry).getId();
    }

    /** Mint a real hashed, actor-bound token and return its plaintext. */
    private String issueAgentToken(String name, List<String> scopes) {
        TokenCreateRequestDTO dto = TokenCreateRequestDTO.builder()
                .name(name)
                .scopes(scopes)
                .actorId(agentActorId)
                .build();
        return apiTokenService.createToken(dto, OWNER).getToken();
    }

    private String humanJwt() {
        return jwtUtil.generateToken(OWNER);
    }

    // ── AC 1: no vault scope → 403 VAULT_SCOPE_REQUIRED everywhere ───────────

    @Test
    @DisplayName("AC1: token without a vault grant is refused on every vault endpoint")
    void scopelessAgentTokenIsRefusedOnEveryVaultEndpoint() throws Exception {
        long entryA = saveEntry("shared-searchable-entry", "/personal", false);
        String token = issueAgentToken("scopeless", List.of("read", "write"));

        // The four reads the card names: detail, list, search, export.
        mockMvc.perform(get("/api/v1/vault/entries/" + entryA)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"))
                .andExpect(jsonPath("$.message").value(containsString("VAULT_SCOPE_REQUIRED")));

        mockMvc.perform(get("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        mockMvc.perform(get("/api/v1/vault/search").param("q", "shared")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        mockMvc.perform(get("/api/v1/vault/export")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        // The auxiliary GETs the MCP vault flow calls (master-password status/salt, v2
        // params) sit behind the same gate — a token with no grant may not even probe
        // the key hierarchy.
        mockMvc.perform(get("/api/v1/vault/master-password/status")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        mockMvc.perform(get("/api/v1/vault/v2/params")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        // Vault writes are human-only: no scope shape lets a token create, update or
        // delete an entry.
        mockMvc.perform(post("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"agent write\",\"passwordEncrypted\":{\"ciphertext\":\"ZmFrZQ==\",\"iv\":\"AQID\"}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        mockMvc.perform(put("/api/v1/vault/entries/" + entryA)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"agent edit\",\"passwordEncrypted\":{\"ciphertext\":\"ZmFrZQ==\",\"iv\":\"AQID\"}}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        mockMvc.perform(delete("/api/v1/vault/entries/" + entryA)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
    }

    // ── AC 2: vault:read:<id> sees exactly that entry ────────────────────────

    @Test
    @DisplayName("AC2: vault:read:<id> reads only the named entry; list hides the rest entirely")
    void readGrantSeesOnlyTheNamedEntry() throws Exception {
        long granted = saveEntry("granted-entry", "/personal", false);
        long other = saveEntry("other-entry", "/personal", false);
        String token = issueAgentToken("one-entry", List.of("read", "vault:read:" + granted));

        mockMvc.perform(get("/api/v1/vault/entries/" + granted)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(granted));

        mockMvc.perform(get("/api/v1/vault/entries/" + other)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        // The list carries only the granted entry — the card's AC is explicit that an
        // out-of-scope entry must not appear even as a title.
        mockMvc.perform(get("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(granted))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("other-entry"))));

        mockMvc.perform(get("/api/v1/vault/search").param("q", "entry")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(granted));

        mockMvc.perform(get("/api/v1/vault/export")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(granted));
    }

    @Test
    @DisplayName("AC2b: vault:group:<path> covers the folder and its descendants, nothing else")
    void groupGrantCoversTheFolderOnly() throws Exception {
        long inWork = saveEntry("work-entry", "/work", false);
        long inWorkDb = saveEntry("work-db-entry", "/work/db", false);
        long personal = saveEntry("personal-entry", "/personal", false);
        long ungrouped = saveEntry("ungrouped-entry", null, false);
        String token = issueAgentToken("group-scope", List.of("read", "vault:group:/work"));

        mockMvc.perform(get("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("personal-entry"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("ungrouped-entry"))));

        mockMvc.perform(get("/api/v1/vault/entries/" + inWorkDb)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(inWorkDb));

        mockMvc.perform(get("/api/v1/vault/entries/" + inWork)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/vault/entries/" + personal)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        // An entry in no folder is in no folder a human granted.
        mockMvc.perform(get("/api/v1/vault/entries/" + ungrouped)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
    }

    // ── AC 3: the human session is unchanged ─────────────────────────────────

    @Test
    @DisplayName("AC3: a human JWT session reads its whole vault as before, and is not audited")
    void humanSessionIsUnchanged() throws Exception {
        long a = saveEntry("human-entry-a", "/personal", false);
        long b = saveEntry("human-entry-b", "/hosts", true);

        mockMvc.perform(get("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + humanJwt()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));

        mockMvc.perform(get("/api/v1/vault/entries/" + b)
                        .header("Authorization", "Bearer " + humanJwt()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(b))
                .andExpect(jsonPath("$.sensitive").value(true));

        mockMvc.perform(get("/api/v1/vault/search").param("q", "human")
                        .header("Authorization", "Bearer " + humanJwt()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));

        mockMvc.perform(get("/api/v1/vault/export")
                        .header("Authorization", "Bearer " + humanJwt()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));

        // The audit answers "what did the AGENTS read"; a human browsing their own vault
        // page would flood it, so human reads deliberately write no rows.
        Integer auditRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM vault_read_audit", Integer.class);
        org.junit.jupiter.api.Assertions.assertEquals(0, auditRows,
                "human vault reads must not write audit rows");
    }

    // ── AC 4: an entry holding another actor's token is unreachable ──────────

    @Test
    @DisplayName("AC4: an agent cannot read the entry holding another actor's token")
    void agentCannotReadEntryHoldingAnotherActorToken() throws Exception {
        // A made-up w4a_-shaped blob — the shape of the incident's payload, not a real
        // credential. The server never decrypts; the bytes are opaque to it anyway.
        long tokenEntry = saveEntry("actor-7-api-token", "/tokens", true);
        vaultEntryRepository.findById(tokenEntry).ifPresent(entry -> {
            entry.setPasswordEncrypted(
                    ("w4a_" + "0".repeat(64)).getBytes(StandardCharsets.UTF_8));
            vaultEntryRepository.save(entry);
        });
        long benign = saveEntry("benign-entry", "/personal", false);

        // The incident's credential: a plain read/write agent token.
        String scopeless = issueAgentToken("incident-like", List.of("read", "write"));
        mockMvc.perform(get("/api/v1/vault/entries/" + tokenEntry)
                        .header("Authorization", "Bearer " + scopeless))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        // Even a token granted a DIFFERENT entry cannot reach this one.
        String grantedElsewhere = issueAgentToken("granted-elsewhere",
                List.of("read", "vault:read:" + benign));
        mockMvc.perform(get("/api/v1/vault/entries/" + tokenEntry)
                        .header("Authorization", "Bearer " + grantedElsewhere))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
    }

    // ── AC 5: every agent read is audited ────────────────────────────────────

    @Test
    @DisplayName("AC5: agent reads land in vault_read_audit — served and refused alike")
    void agentReadIsAudited() throws Exception {
        long granted = saveEntry("audited-entry", "/personal", true);
        long other = saveEntry("refused-entry", "/personal", false);
        String token = issueAgentToken("audited", List.of("read", "vault:read:" + granted));

        mockMvc.perform(get("/api/v1/vault/entries/" + granted)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/vault/entries/" + other)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        // The served detail read: actor, entry, time — the card's three fields.
        jdbcTemplate.query(
                "SELECT actor_id, token_id, user_id, entry_id, operation, granted, sensitive, created_at "
                        + "FROM vault_read_audit WHERE entry_id = ? AND operation = 'detail' AND granted = TRUE",
                rs -> {
                    org.junit.jupiter.api.Assertions.assertEquals(agentActorId, rs.getLong("actor_id"));
                    org.junit.jupiter.api.Assertions.assertEquals(ownerId, rs.getLong("user_id"));
                    org.junit.jupiter.api.Assertions.assertEquals(granted, rs.getLong("entry_id"));
                    org.junit.jupiter.api.Assertions.assertNotNull(rs.getTimestamp("created_at"),
                            "the audit row must carry a time");
                    org.junit.jupiter.api.Assertions.assertTrue(rs.getBoolean("sensitive"),
                            "the entry's sensitive flag is copied into the audit");
                },
                granted);

        // The refused probe is audited too — the incident was an agent walking entry ids,
        // and the log has to show the walk, not only the doors that opened.
        Integer refused = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM vault_read_audit WHERE entry_id = ? AND granted = FALSE",
                Integer.class, other);
        org.junit.jupiter.api.Assertions.assertEquals(1, refused,
                "a refused detail read must leave an audit row");

        // The list read is audited with its operation and the entry it served.
        Integer listRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM vault_read_audit WHERE operation = 'list' AND entry_id = ?",
                Integer.class, granted);
        org.junit.jupiter.api.Assertions.assertEquals(1, listRows,
                "a collection read is audited per served entry");
    }

    // ── scope grammar at issue time ──────────────────────────────────────────

    @Test
    @DisplayName("vault scopes are validated at issue time: well-formed accepted, malformed 400")
    void vaultScopeGrammarAtIssueTime() throws Exception {
        // A human session mints a token with a well-formed grant.
        mockMvc.perform(post("/api/v1/tokens")
                        .header("Authorization", "Bearer " + humanJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"scoped\",\"scopes\":[\"read\",\"vault:read:24,89\",\"vault:group:/work\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").isNotEmpty());

        // Malformed grants are refused where they are written — a scope that is stored
        // but never parses at request time reads as granted and behaves as denied.
        for (String bad : List.of("vault:read:", "vault:read:abc", "vault:read:24,,89",
                "vault:read:0", "vault:group:", "vault:group:/a b")) {
            mockMvc.perform(post("/api/v1/tokens")
                            .header("Authorization", "Bearer " + humanJwt())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"bad-scope\",\"scopes\":[\"read\",\"" + bad + "\"]}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(containsString("vault scope")));
        }
    }

    // ── the sensitive flag round-trips (V51) ─────────────────────────────────

    // ── trailing slash in a group grant (WIKI4AI-145, follow-up to !157 review) ──

    /**
     * The review's miss: a grant written as {@code vault:group:/work/} names the same
     * folder as {@code vault:group:/work}, but the matcher compared the stored text
     * literally and an entry whose {@code group_path} is exactly {@code /work} slipped
     * through. Two halves, both end-to-end: issuance accepts the slashed spelling and
     * STORES the canonical one, and the grant then covers the folder itself, its
     * descendants, and — unchanged — nothing of the sibling {@code /work-secret}.
     */
    @Test
    @DisplayName("WI-145: vault:group:/work/ is accepted, stored normalized, and covers /work and /work/child but not /work-secret")
    void groupGrantWithTrailingSlashIsNormalizedAtIssueAndCoversTheFolder() throws Exception {
        long inWork = saveEntry("slash-work-entry", "/work", false);
        long inWorkChild = saveEntry("slash-work-child-entry", "/work/child", false);
        long sibling = saveEntry("slash-work-secret-entry", "/work-secret", false);
        long personal = saveEntry("slash-personal-entry", "/personal", false);

        String body = "{\"name\":\"slash-grant\",\"actorId\":" + agentActorId
                + ",\"scopes\":[\"read\",\"vault:group:/work/\"]}";
        String created = mockMvc.perform(post("/api/v1/tokens")
                        .header("Authorization", "Bearer " + humanJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.metadata.scopes", org.hamcrest.Matchers.hasItem("vault:group:/work")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("/work/"))))
                .andReturn().getResponse().getContentAsString();

        long tokenId = objectMapper.readTree(created).get("metadata").get("id").asLong();
        String token = objectMapper.readTree(created).get("token").asText();

        // The row itself carries the canonical spelling — normalization happens before
        // the write, not only in the response.
        String storedScopes = jdbcTemplate.queryForObject(
                "SELECT scopes FROM api_tokens WHERE id = ?", String.class, tokenId);
        org.junit.jupiter.api.Assertions.assertNotNull(storedScopes);
        org.junit.jupiter.api.Assertions.assertTrue(storedScopes.contains("vault:group:/work"),
                "the canonical grant must be stored");
        org.junit.jupiter.api.Assertions.assertFalse(storedScopes.contains("/work/"),
                "the trailing slash must not survive into the row");

        // The grant now covers the folder itself and its descendants — the list shows
        // exactly those two — and the sibling stays out.
        mockMvc.perform(get("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("slash-work-secret-entry"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("slash-personal-entry"))));

        mockMvc.perform(get("/api/v1/vault/entries/" + inWork)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(inWork));

        mockMvc.perform(get("/api/v1/vault/entries/" + inWorkChild)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/vault/entries/" + sibling)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        mockMvc.perform(get("/api/v1/vault/entries/" + personal)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
    }

    @Test
    @DisplayName("WI-145: a legacy row storing 'vault:group:/work/' works without re-issue; rotation rewrites it normalized")
    void legacySlashedGrantWorksAndRotationNormalizesIt() throws Exception {
        long inWork = saveEntry("legacy-work-entry", "/work", false);
        long inWorkChild = saveEntry("legacy-work-child-entry", "/work/child", false);
        long sibling = saveEntry("legacy-work-secret-entry", "/work-secret", false);

        String token = issueAgentToken("legacy-slash-grant", List.of("read", "vault:group:/work"));

        // Simulate a token issued before the normalization: rewrite the row behind the
        // API into the old slashed spelling. The matcher must still honour it.
        jdbcTemplate.update("UPDATE api_tokens SET scopes = 'read vault:group:/work/' WHERE name = ?",
                "legacy-slash-grant");
        apiTokenService.clearValidationCache();

        mockMvc.perform(get("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));

        mockMvc.perform(get("/api/v1/vault/entries/" + inWork)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(inWork));

        mockMvc.perform(get("/api/v1/vault/entries/" + inWorkChild)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/vault/entries/" + sibling)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

        // Rotation is an issuance: the replacement row carries the canonical spelling.
        long oldId = jdbcTemplate.queryForObject(
                "SELECT id FROM api_tokens WHERE name = ?", Long.class, "legacy-slash-grant");
        String rotated = mockMvc.perform(post("/api/v1/tokens/{id}/rotate", oldId)
                        .header("Authorization", "Bearer " + humanJwt()))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long newId = objectMapper.readTree(rotated).get("metadata").get("id").asLong();

        String newStoredScopes = jdbcTemplate.queryForObject(
                "SELECT scopes FROM api_tokens WHERE id = ?", String.class, newId);
        org.junit.jupiter.api.Assertions.assertTrue(newStoredScopes.contains("vault:group:/work"),
                "the rotated row carries the group grant");
        org.junit.jupiter.api.Assertions.assertFalse(newStoredScopes.contains("/work/"),
                "rotation stores the normalized spelling, not the legacy one");
    }

    @Test
    @DisplayName("sensitive flag: set on create, kept when a request omits it, audited on agent reads")
    void sensitiveFlagRoundTrips() throws Exception {
        String body = "{\"title\":\"flagged-entry\",\"passwordEncrypted\":{\"ciphertext\":\"ZmFrZQ==\",\"iv\":\"AQIDBAUG\"},\"groupPath\":\"/hosts\",\"sensitive\":true}";
        String created = mockMvc.perform(post("/api/v1/vault/entries")
                        .header("Authorization", "Bearer " + humanJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.sensitive").value(true))
                .andReturn().getResponse().getContentAsString();

        long id = objectMapper.readTree(created).get("id").asLong();

        // An update that does not name the flag (the current frontend) must not clear it.
        String updateWithoutFlag = "{\"title\":\"flagged-entry-renamed\",\"passwordEncrypted\":{\"ciphertext\":\"ZmFrZQ==\",\"iv\":\"AQIDBAUG\"},\"groupPath\":\"/hosts\"}";
        mockMvc.perform(put("/api/v1/vault/entries/" + id)
                        .header("Authorization", "Bearer " + humanJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateWithoutFlag))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sensitive").value(true));

        // An explicit false clears it.
        mockMvc.perform(put("/api/v1/vault/entries/" + id)
                        .header("Authorization", "Bearer " + humanJwt())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"flagged-entry-renamed\",\"passwordEncrypted\":{\"ciphertext\":\"ZmFrZQ==\",\"iv\":\"AQIDBAUG\"},\"groupPath\":\"/hosts\",\"sensitive\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sensitive").value(false));
    }
}
