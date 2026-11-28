package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ResourceActionsRequestDTO;
import com.wiki4ai.dto.ResourceActionRequestDTO;
import com.wiki4ai.dto.ResourceAvailabilityRequestDTO;
import com.wiki4ai.dto.ResourceOverrideRequestDTO;
import com.wiki4ai.dto.ResourceRequestDTO;
import com.wiki4ai.dto.TokenCreateRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.VaultEntry;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.VaultEntryRepository;
import com.wiki4ai.service.ApiTokenService;
import com.wiki4ai.service.AuthService;
import com.wiki4ai.config.JwtUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-140: the {@code admin:resources} scope — a narrowed administrative grant for
 * the resource family, without the full {@code admin} scope.
 *
 * <p><b>What the card promises and this class pins.</b> A token carrying
 * {@code admin:resources} may perform the resource-management mutations — the ledger's
 * create/update/delete and a resource's availability, override and actions — and may do
 * nothing else that {@code admin} would open: not the vault, not tokens, not users, not
 * a project's escalation policy, not an <i>actor's</i> availability or override. A token
 * without the scope behaves exactly as before (mutations still 403), and the full
 * {@code admin} scope still satisfies every resource mutation (the new scope is a
 * narrowing, never a replacement). Human sessions are untouched.
 *
 * <p><b>Why real tokens and the real filter chain.</b> The rule lives in two places that
 * only meet end to end: the verb gate in {@code ApiTokenScopeAuthorizationManager}
 * (registered by {@code SecurityConfig} on {@code anyRequest()}) and the service-level
 * {@code requireResourceAdmin} behind the controller. A {@code @WebMvcTest} with
 * security excluded, or a mocked chain, would test neither. So this class mints real
 * hashed tokens through {@code ApiTokenService} and calls the real endpoints with them,
 * exactly like {@code VaultAgentScopeIntegrationTest} — and shares that class's Spring
 * context (same annotation set) so the suite does not grow another context.
 *
 * <p><b>The two gates stay distinguishable from the outside</b>, and the assertions
 * exploit that: a refusal from the verb gate names the missing scope in the ladder's
 * sentence ("... lacks the 'admin:resources' scope required for PUT ..."), a refusal
 * from the service names the ADMIN-or-scope rule in {@code requireResourceAdmin}'s
 * sentence. Which sentence arrives tells the reader which gate decided — that is the
 * audit property the card asked the denial reason to keep.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "security.enabled=true")
class AdminResourcesScopeIntegrationTest {

    private static final String ADMIN_USER = "w140_admin";
    private static final String OWNER_USER = "w140_owner";
    private static final String AGENT_HANDLE = "w140-agent";
    private static final String RESOURCE_KEY = "w140-gpu";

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

    private Long adminId;
    private Long ownerId;
    private Long agentActorId;

    /**
     * Row-level cleanup (children before parents), same reasoning as
     * {@code VaultAgentScopeIntegrationTest}: the H2 "testdb" is shared by name across
     * the JVM and {@code @DirtiesContext} would drop the schema other classes are
     * reading. Every name here is unique to this class so the shared context stays
     * shared.
     */
    @BeforeEach
    void setUp() {
        cleanState();

        User admin = new User();
        admin.setUsername(ADMIN_USER);
        admin.setEmail(ADMIN_USER + "@test.local");
        admin.setPassword(authService.encodePassword("a-real-password-123"));
        admin.setRole(Role.ADMIN);
        adminId = userRepository.save(admin).getId();

        User owner = new User();
        owner.setUsername(OWNER_USER);
        owner.setEmail(OWNER_USER + "@test.local");
        owner.setPassword(authService.encodePassword("a-real-password-123"));
        owner.setRole(Role.USER);
        ownerId = userRepository.save(owner).getId();

        Actor agent = Actor.builder()
                .handle(AGENT_HANDLE)
                .displayName("WIKI4AI-140 test agent")
                .kind(Actor.KIND_AGENT)
                .status(Actor.STATUS_ACTIVE)
                .presenceStatus(Actor.PRESENCE_IDLE)
                .ownerUserId(ownerId)
                .capacity(1)
                .build();
        agentActorId = actorRepository.save(agent).getId();

        // The resource the tests act on, created through the real endpoint by the admin
        // session — which doubles as the human-JWT baseline for a management mutation.
        createResourceThroughAdmin(RESOURCE_KEY);
    }

    @org.junit.jupiter.api.AfterEach
    void cleanUp() {
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM resource_action_results");
        jdbcTemplate.execute("DELETE FROM resource_actions");
        jdbcTemplate.execute("DELETE FROM resource_overrides");
        jdbcTemplate.execute("DELETE FROM resource_availability");
        jdbcTemplate.execute("DELETE FROM reservations");
        jdbcTemplate.execute("DELETE FROM resources");
        jdbcTemplate.execute("DELETE FROM vault_read_audit");
        vaultEntryRepository.deleteAll();
        apiTokenRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM refresh_tokens");
        actorRepository.findByHandle(AGENT_HANDLE).ifPresent(actorRepository::delete);
        userRepository.findByUsername(OWNER_USER).ifPresent(userRepository::delete);
        userRepository.findByUsername(ADMIN_USER).ifPresent(userRepository::delete);
        apiTokenService.clearValidationCache();
    }

    private void createResourceThroughAdmin(String key) {
        try {
            mockMvc.perform(post("/api/v1/resources")
                            .header("Authorization", "Bearer " + jwtUtil.generateToken(ADMIN_USER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                    .key(key).name("W140 test GPU").capacity(2).build())))
                    .andExpect(status().isCreated());
        } catch (Exception e) {
            throw new IllegalStateException("fixture resource could not be created: " + e, e);
        }
    }

    /** Mint a real hashed, agent-bound token and return its plaintext. */
    private String issueAgentToken(String name, List<String> scopes) {
        return apiTokenService.createToken(TokenCreateRequestDTO.builder()
                .name(name)
                .scopes(scopes)
                .actorId(agentActorId)
                .build(), OWNER_USER).getToken();
    }

    /** A real hashed token owned by the admin user and bound to no actor. */
    private String issueUnboundToken(String name, List<String> scopes) {
        return apiTokenService.createToken(TokenCreateRequestDTO.builder()
                .name(name)
                .scopes(scopes)
                .build(), ADMIN_USER).getToken();
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }

    private String adminJwt() {
        return jwtUtil.generateToken(ADMIN_USER);
    }

    private String availabilityBody() throws Exception {
        return objectMapper.writeValueAsString(ResourceAvailabilityRequestDTO.builder()
                .days("Mon-Fri").from("07:00").to("17:00").tz("Europe/Bratislava").build());
    }

    private String overrideBody() throws Exception {
        return objectMapper.writeValueAsString(ResourceOverrideRequestDTO.builder()
                .mode("off").to("2099-01-01T00:00:00Z").note("w140 maintenance").build());
    }

    private String actionsBody() throws Exception {
        return objectMapper.writeValueAsString(ResourceActionsRequestDTO.builder()
                .onStart(ResourceActionRequestDTO.builder()
                        .kind("wol").payload(Map.of("mac", "AA:BB:CC:DD:EE:FF")).build())
                .build());
    }

    /** A vault entry with literal fake ciphertext — the server never decrypts anything. */
    private long saveVaultEntry(String title) {
        VaultEntry entry = VaultEntry.builder()
                .userId(ownerId)
                .title(title)
                .passwordEncrypted("fake-ciphertext-bytes".getBytes(StandardCharsets.UTF_8))
                .iv(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12})
                .groupPath("/w140")
                .sensitive(false)
                .build();
        return vaultEntryRepository.save(entry).getId();
    }

    // ── AC 1: admin:resources opens the resource-management mutations ─────────

    @Nested
    @DisplayName("admin:resources on an agent token manages the resource family")
    class ManagesTheFamily {

        @Test
        @DisplayName("PUT availability, POST override, PUT actions all pass both gates")
        void scheduleMutationsPass() throws Exception {
            String token = issueAgentToken("w140-sched", List.of("admin:resources"));

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityBody()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.days").value("Mon-Fri"));

            mockMvc.perform(post("/api/v1/resources/" + RESOURCE_KEY + "/override")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(overrideBody()))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.mode").value("off"));

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/actions")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(actionsBody()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.onStart.kind").value("wol"));
        }

        @Test
        @DisplayName("the ledger itself — create, update, delete — passes too")
        void ledgerMutationsPass() throws Exception {
            String token = issueAgentToken("w140-ledger", List.of("admin:resources"));

            mockMvc.perform(post("/api/v1/resources")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                    .key("w140-new").name("created by scope").capacity(1).build())))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.key").value("w140-new"));

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY)
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                    .key(RESOURCE_KEY).name("renamed by scope").capacity(4).build())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value("renamed by scope"));

            mockMvc.perform(delete("/api/v1/resources/w140-new")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isNoContent());
        }
    }

    // ── AC 2: the scope stops at the family ──────────────────────────────────

    @Nested
    @DisplayName("admin:resources opens nothing outside the resource family")
    class StopsAtTheFamily {

        @Test
        @DisplayName("the vault stays closed — the 264 grammar is a separate grant")
        void vaultStaysClosed() throws Exception {
            String token = issueAgentToken("w140-vault", List.of("admin:resources"));

            mockMvc.perform(get("/api/v1/vault/entries")
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));

            mockMvc.perform(post("/api/v1/vault/entries")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"title\":\"x\",\"password\":\"y\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("VAULT_SCOPE_REQUIRED"));
        }

        @Test
        @DisplayName("a real vault grant keeps working next to it — this card changes nothing there")
        void vaultGrantUnaffected() throws Exception {
            long entryId = saveVaultEntry("w140 entry");
            String token = issueAgentToken("w140-vault-ok",
                    List.of("admin:resources", "vault:read:" + entryId));

            mockMvc.perform(get("/api/v1/vault/entries/" + entryId)
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isOk());

            // and the family grant still works on the same token
            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityBody()))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("tokens, users and the escalation policy stay refused by the verb gate")
        void otherFamiliesRefused() throws Exception {
            String token = issueAgentToken("w140-others", List.of("admin:resources"));

            // tokens: GET asks read, POST asks write — the gate decides before any
            // controller, so even the minting guard is never reached.
            assertRefusedWithScopeWord(
                    get("/api/v1/tokens").header("Authorization", bearer(token)), "'read' scope");
            assertRefusedWithScopeWord(
                    post("/api/v1/tokens")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"self-mint\",\"scopes\":[\"admin\"]}"),
                    "'write' scope");

            // users (the admin surface)
            assertRefusedWithScopeWord(
                    get("/api/v1/admin/users").header("Authorization", bearer(token)),
                    "'read' scope");
            assertRefusedWithScopeWord(
                    put("/api/v1/admin/users/" + ownerId + "/role")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"role\":\"ADMIN\"}"),
                    "'write' scope");

            // a project's escalation policy
            assertRefusedWithScopeWord(
                    put("/api/v1/projects/999999/escalation-policy")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"mandate\":\"x\"}"),
                    "'write' scope");
        }

        @Test
        @DisplayName("an ACTOR's availability/override is a different family — refused, naming 'write'")
        void actorAvailabilityStaysRefused() throws Exception {
            String token = issueAgentToken("w140-actor", List.of("admin:resources"));

            // The path shape is the same as the resource one — which is exactly why the
            // carve-out is spelled out per path and not by a wildcard. The gate refuses
            // for lacking 'write'; the service rule (owner-or-admin) is never reached.
            assertRefusedWithScopeWord(
                    put("/api/v1/actors/" + agentActorId + "/availability")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"days\":\"Mon-Fri\",\"from\":\"08:00\",\"to\":\"16:00\"}"),
                    "'write' scope");
            assertRefusedWithScopeWord(
                    post("/api/v1/actors/" + agentActorId + "/override")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"mode\":\"on\",\"to\":\"2099-01-01T00:00:00Z\"}"),
                    "'write' scope");
        }

        @Test
        @DisplayName("reservations and adapter reports keep their own rules — the scope grants neither")
        void reservationsUnchanged() throws Exception {
            String token = issueAgentToken("w140-res", List.of("admin:resources"));

            assertRefusedWithScopeWord(
                    post("/api/v1/resources/" + RESOURCE_KEY + "/reserve")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"slots\":1}"),
                    "'write' scope");
            assertRefusedWithScopeWord(
                    post("/api/v1/resources/" + RESOURCE_KEY + "/action-results")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"action\":\"on_start\",\"kind\":\"wol\",\"at\":\"2026-11-23T07:00:00Z\",\"status\":\"ok\"}"),
                    "'write' scope");
        }

        @Test
        @DisplayName("the grant is about managing: it opens no GET — reads still ask 'read'")
        void readsStillAskRead() throws Exception {
            String token = issueAgentToken("w140-read", List.of("admin:resources"));

            assertRefusedWithScopeWord(
                    get("/api/v1/resources").header("Authorization", bearer(token)),
                    "'read' scope");
            assertRefusedWithScopeWord(
                    get("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(token)),
                    "'read' scope");
        }
    }

    // ── AC 3: default behavior without the scope is unchanged ─────────────────

    @Nested
    @DisplayName("tokens without the scope behave exactly as before")
    class UnchangedWithoutScope {

        @Test
        @DisplayName("the default read+write token still gets its 403 from the service")
        void defaultTokenStillRefused() throws Exception {
            // createToken with no scopes means DEFAULT_SCOPES = read+write. The verb
            // gate lets write through (unchanged); requireResourceAdmin refuses
            // (unchanged) — and its sentence, not the ladder's, arrives.
            String token = issueAgentToken("w140-default", List.of());

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityBody()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("Forbidden"))
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("'admin' or 'admin:resources'")));

            mockMvc.perform(post("/api/v1/resources/" + RESOURCE_KEY + "/override")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(overrideBody()))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("a read-only token is refused by the gate, and the denial names the family grant")
        void readOnlyTokenDenialNamesFamily() throws Exception {
            String token = issueAgentToken("w140-ro", List.of("read"));

            // The remedy for this caller is the family grant, not 'write' — a
            // write-only token passes the gate but is refused by the service, so the
            // denial reason on these paths says 'admin:resources'.
            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityBody()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("Forbidden"))
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("'admin:resources' scope")));
        }
    }

    // ── AC 4: the full admin scope still satisfies everything (regression) ───

    @Nested
    @DisplayName("the full admin scope is untouched — narrowing, not replacement")
    class FullAdminRegression {

        @Test
        @DisplayName("an unbound admin-scope token still manages the whole family")
        void adminTokenStillWorks() throws Exception {
            // Owned by the admin user but bound to no actor: the agent guard only
            // refuses 'admin' on AGENT-bound tokens, and an unbound token proves the
            // service's scope branch (not the owner's ADMIN role) is what answers here.
            String token = issueUnboundToken("w140-admin", List.of("admin"));

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityBody()))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/v1/resources/" + RESOURCE_KEY + "/override")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(overrideBody()))
                    .andExpect(status().isCreated());

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/actions")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(actionsBody()))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("the human session is untouched: ADMIN JWT passes, USER JWT is refused by the service")
        void humanSessionsUnchanged() throws Exception {
            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(adminJwt()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityBody()))
                    .andExpect(status().isOk());

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(jwtUtil.generateToken(OWNER_USER)))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityBody()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("ADMIN user")));
        }
    }

    // ── AC 5: issuance validation ────────────────────────────────────────────

    @Nested
    @DisplayName("token issuance accepts the exact scope and refuses near-misses")
    class IssuanceValidation {

        @Test
        @DisplayName("'admin:resources' is accepted — also on an agent-bound token")
        void exactScopeAccepted() throws Exception {
            mockMvc.perform(post("/api/v1/tokens")
                            .header("Authorization", bearer(adminJwt()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"w140-issue\",\"scopes\":[\"admin:resources\"]}"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.metadata.scopes").value(
                            org.hamcrest.Matchers.hasItem("admin:resources")));

            // The point of the card: the agent guard refuses 'admin' on an agent-bound
            // token, and 'admin:resources' must survive exactly where 'admin' does not.
            mockMvc.perform(post("/api/v1/tokens")
                            .header("Authorization", bearer(adminJwt()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"w140-issue-agent\",\"scopes\":[\"admin:resources\"],"
                                    + "\"actorId\":" + agentActorId + "}"))
                    .andExpect(status().isCreated());
        }

        @Test
        @DisplayName("near-misses are unknown scopes: 400, naming the value")
        void nearMissesRejected() throws Exception {
            for (String bad : List.of("admin:resources:", "admin:resource", "admin:resourcez",
                    "resources:admin")) {
                mockMvc.perform(post("/api/v1/tokens")
                                .header("Authorization", bearer(adminJwt()))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"name\":\"w140-bad\",\"scopes\":[\"" + bad + "\"]}"))
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.message")
                                .value(org.hamcrest.Matchers.containsString(bad)));
            }
        }

        @Test
        @DisplayName("the agent guard on the full 'admin' scope is untouched")
        void agentGuardOnFullAdminUntouched() throws Exception {
            mockMvc.perform(post("/api/v1/tokens")
                            .header("Authorization", bearer(adminJwt()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"w140-nope\",\"scopes\":[\"admin\"],"
                                    + "\"actorId\":" + agentActorId + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("'admin'")));
        }
    }

    private void assertRefusedWithScopeWord(MockHttpServletRequestBuilder request, String scopeWord)
            throws Exception {
        mockMvc.perform(request)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("Forbidden"))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString(scopeWord)));
    }
}
