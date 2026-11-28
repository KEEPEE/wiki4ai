package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtUtil;
import com.wiki4ai.dto.ActorAvailabilityRequestDTO;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.ResourceActionsRequestDTO;
import com.wiki4ai.dto.ResourceActionRequestDTO;
import com.wiki4ai.dto.ResourceAvailabilityRequestDTO;
import com.wiki4ai.dto.ResourceOverrideRequestDTO;
import com.wiki4ai.dto.ResourceRequestDTO;
import com.wiki4ai.dto.TokenCreateRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.service.ApiTokenService;
import com.wiki4ai.service.AuthService;
import com.wiki4ai.service.ProjectService;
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
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-141: the ADMIN-role branch of an authorization decision no longer inherits
 * into an agent token just because the token's <b>owner account</b> is ADMIN.
 *
 * <p><b>The hole this class pins shut.</b> Every {@code w4a_} token belongs to a user
 * account, and on this instance every agent token belongs to an ADMIN account. The
 * gates audited by the card — the resource ledger/schedule/actions, releasing another
 * actor's reservation, writing an actor's availability, private-project visibility —
 * asked {@code user.getRole() == Role.ADMIN} and stopped there: a token carrying only
 * {@code read}+{@code write} walked through, because the <i>account behind the token</i>
 * was an administrator. The director's review note on MR !160 named exactly this
 * ("requireResourceAdmin najprv pustí každého, kto má user.getRole() == ADMIN …
 * Rovnakú kontrolu treba spraviť v release a všade, kde sa používa Role.ADMIN").
 *
 * <p><b>Why the WI-140 test does not cover this.</b> {@code AdminResourcesScopeIntegrationTest}
 * mints its agent tokens under a USER-role owner, so its 403s never exercised the role
 * branch — the branch that made the hole a hole. Here every probe token is minted under
 * an <b>ADMIN</b> owner. Before the fix, each 403 asserted below answered 2xx; the
 * assertions are the regression.
 *
 * <p><b>What must stay open.</b> The scope ladder is a grant of the credential itself
 * and is untouched: an {@code admin}-scope token of the same ADMIN owner is still served
 * (the ladder rung, not the role branch, decides), an {@code admin:resources} token is
 * still served on the resource family (WIKI4AI-140), the human ADMIN session is still
 * served everywhere, and the actor's own human owner still writes its own schedule.
 * Those positive controls are as load-bearing as the 403s — the card forbids loosening
 * anything, in either direction.
 *
 * <p><b>Real tokens, real filter chain</b>, same reasoning as {@code AdminResourcesScopeIntegrationTest}
 * (whose annotation set this class shares so the suite does not grow another Spring
 * context): the rule spans the verb gate and the service gate, and only an end-to-end
 * call meets them. The two refusals stay distinguishable by their sentence — the verb
 * gate names the missing scope of the ladder, the service names the ADMIN-or-scope rule
 * — and the assertions read the service's sentence to prove the request reached the
 * service gate and was refused <i>there</i>.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "security.enabled=true")
class AdminRoleAgentTokenGuardIntegrationTest {

    private static final String ADMIN_USER = "w141_admin";
    private static final String OWNER_USER = "w141_owner";
    private static final String AGENT_HANDLE = "w141-agent";
    private static final String OTHER_HANDLE = "w141-other";
    private static final String RESOURCE_KEY = "w141-gpu";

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

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectService projectService;

    private Long adminId;
    private Long ownerId;
    private Long agentActorId;
    private Long otherActorId;

    /**
     * Row-level cleanup (children before parents), same reasoning as the WI-140 class:
     * the H2 "testdb" is shared by name across the JVM, every name here is unique to
     * this class, and {@code @DirtiesContext} would drop the schema other classes are
     * reading.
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

        // The agent whose tokens probe the gates: owned by the ADMIN account, so every
        // token minted for it has an ADMIN owner — the exact shape of the hole.
        agentActorId = saveActor(AGENT_HANDLE, adminId);
        // A foreign actor: writing its schedule is not an owner act, so the probe
        // tokens can only pass the old role branch — nothing else lets them in.
        otherActorId = saveActor(OTHER_HANDLE, ownerId);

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
        jdbcTemplate.execute("DELETE FROM actor_overrides");
        jdbcTemplate.execute("DELETE FROM actor_availability");
        // project_permissions is an element collection with its own child table, and
        // project_actors is a child of projects — both before their parents.
        jdbcTemplate.execute("DELETE FROM project_permission_values");
        jdbcTemplate.execute("DELETE FROM project_permissions");
        jdbcTemplate.execute("DELETE FROM project_actors");
        projectRepository.deleteAll();
        apiTokenRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM refresh_tokens");
        actorRepository.findByHandle(AGENT_HANDLE).ifPresent(actorRepository::delete);
        actorRepository.findByHandle(OTHER_HANDLE).ifPresent(actorRepository::delete);
        userRepository.findByUsername(OWNER_USER).ifPresent(userRepository::delete);
        userRepository.findByUsername(ADMIN_USER).ifPresent(userRepository::delete);
        apiTokenService.clearValidationCache();
    }

    private Long saveActor(String handle, Long ownerUserId) {
        Actor actor = Actor.builder()
                .handle(handle)
                .displayName("WIKI4AI-141 test actor")
                .kind(Actor.KIND_AGENT)
                .status(Actor.STATUS_ACTIVE)
                .presenceStatus(Actor.PRESENCE_IDLE)
                .ownerUserId(ownerUserId)
                .capacity(1)
                .build();
        return actorRepository.save(actor).getId();
    }

    private void createResourceThroughAdmin(String key) {
        try {
            mockMvc.perform(post("/api/v1/resources")
                            .header("Authorization", "Bearer " + jwtUtil.generateToken(ADMIN_USER))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                    .key(key).name("W141 test GPU").capacity(2).build())))
                    .andExpect(status().isCreated());
        } catch (Exception e) {
            throw new IllegalStateException("fixture resource could not be created: " + e, e);
        }
    }

    /**
     * Mint a real hashed token under the ADMIN account. {@code actorId} null means
     * unbound; the owner stays ADMIN either way — which is the whole point.
     */
    private String issueAdminOwnedToken(String name, List<String> scopes, Long actorId) {
        return apiTokenService.createToken(TokenCreateRequestDTO.builder()
                .name(name)
                .scopes(scopes)
                .actorId(actorId)
                .build(), ADMIN_USER).getToken();
    }

    /** An ADMIN-owner token carrying only the ordinary ladder rungs. */
    private String readWriteToken(String name) {
        return issueAdminOwnedToken(name, List.of("read", "write"), agentActorId);
    }

    private String bearer(String token) {
        return "Bearer " + token;
    }

    private String adminJwt() {
        return jwtUtil.generateToken(ADMIN_USER);
    }

    private String ownerJwt() {
        return jwtUtil.generateToken(OWNER_USER);
    }

    private String availabilityBody() throws Exception {
        return objectMapper.writeValueAsString(ResourceAvailabilityRequestDTO.builder()
                .days("Mon-Fri").from("07:00").to("17:00").tz("Europe/Bratislava").build());
    }

    private String overrideBody() throws Exception {
        return objectMapper.writeValueAsString(ResourceOverrideRequestDTO.builder()
                .mode("off").to("2099-01-01T00:00:00Z").note("w141 maintenance").build());
    }

    private String actionsBody() throws Exception {
        return objectMapper.writeValueAsString(ResourceActionsRequestDTO.builder()
                .onStart(ResourceActionRequestDTO.builder()
                        .kind("wol")
                        .payload(java.util.Map.of("mac", "AA:BB:CC:DD:EE:FF"))
                        .build())
                .build());
    }

    /**
     * The service gate's sentence — proof the request passed the verb gate (the token
     * has {@code write}) and was refused by the service's ADMIN-or-scope rule, not by
     * the scope ladder. Which sentence arrives tells the reader which gate decided.
     */
    private static final String SERVICE_GATE_MESSAGE =
            "as an ADMIN user or with a token that carries the 'admin' or 'admin:resources' scope";

    // ── The regression: resource-family mutations ─────────────────────────────

    @Nested
    @DisplayName("an ADMIN-owned read+write token cannot manage the resource family")
    class ResourceFamilyRefused {

        @Test
        @DisplayName("create, update and delete of the ledger are 403 — before the fix they were 201/200")
        void ledgerRefused() throws Exception {
            String token = readWriteToken("w141-ledger");

            mockMvc.perform(post("/api/v1/resources")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                    .key("w141-new").name("nope").capacity(1).build())))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString(SERVICE_GATE_MESSAGE)));

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY)
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                    .key(RESOURCE_KEY).name("renamed by a token").capacity(4).build())))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString(SERVICE_GATE_MESSAGE)));

            mockMvc.perform(delete("/api/v1/resources/" + RESOURCE_KEY)
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString(SERVICE_GATE_MESSAGE)));
        }

        @Test
        @DisplayName("availability, override and actions — the other two requireResourceAdmin copies — are 403")
        void scheduleAndActionsRefused() throws Exception {
            String token = readWriteToken("w141-schedule");

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityBody()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString(SERVICE_GATE_MESSAGE)));

            mockMvc.perform(post("/api/v1/resources/" + RESOURCE_KEY + "/override")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(overrideBody()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString(SERVICE_GATE_MESSAGE)));

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/actions")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(actionsBody()))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString(SERVICE_GATE_MESSAGE)));
        }
    }

    // ── The regression: releasing somebody else's reservation ─────────────────

    @Nested
    @DisplayName("release: the ADMIN-role operator branch no longer opens for a plain token")
    class ReservationRelease {

        @Test
        @DisplayName("an ADMIN-owned read+write token cannot release another actor's holding — before the fix it could")
        void foreignReleaseRefused() throws Exception {
            long reservationId = reserveAsAgent();
            String probe = issueAdminOwnedToken("w141-release-probe",
                    List.of("read", "write"), null);

            mockMvc.perform(post("/api/v1/reservations/" + reservationId + "/release")
                            .header("Authorization", bearer(probe)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers
                            .containsString("You can only release your own reservations")));
        }

        @Test
        @DisplayName("the holder still releases its own holding — the owner branch is untouched")
        void holderStillReleases() throws Exception {
            long reservationId = reserveAsAgent();
            String holder = issueAdminOwnedToken("w141-holder", List.of("read", "write"), agentActorId);

            mockMvc.perform(post("/api/v1/reservations/" + reservationId + "/release")
                            .header("Authorization", bearer(holder)))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("an admin-scope token of the same ADMIN owner still releases any — the ladder rung decides")
        void adminScopeTokenStillReleases() throws Exception {
            long reservationId = reserveAsAgent();
            String operator = issueAdminOwnedToken("w141-operator",
                    List.of("read", "write", "admin"), null);

            mockMvc.perform(post("/api/v1/reservations/" + reservationId + "/release")
                            .header("Authorization", bearer(operator)))
                    .andExpect(status().isNoContent());
        }

        @Test
        @DisplayName("a human ADMIN session still releases any — the session is the identity")
        void humanAdminStillReleases() throws Exception {
            long reservationId = reserveAsAgent();

            mockMvc.perform(post("/api/v1/reservations/" + reservationId + "/release")
                            .header("Authorization", bearer(adminJwt())))
                    .andExpect(status().isNoContent());
        }

        private long reserveAsAgent() throws Exception {
            String agentToken = issueAdminOwnedToken("w141-holder", List.of("read", "write"), agentActorId);
            MvcResult result = mockMvc.perform(post("/api/v1/resources/" + RESOURCE_KEY + "/reserve")
                            .header("Authorization", bearer(agentToken))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"slots\":\"1\",\"reason\":\"w141 fixture\"}"))
                    .andExpect(status().isCreated())
                    .andReturn();
            JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
            return body.get("id").asLong();
        }
    }

    // ── The regression: an actor's availability and the actor registry ────────

    @Nested
    @DisplayName("actor family: foreign actor, ADMIN-owned token — 403 where the role branch used to pass")
    class ActorFamilyRefused {

        @Test
        @DisplayName("writing a foreign actor's availability is 403 — before the fix it was 200")
        void foreignAvailabilityRefused() throws Exception {
            String token = readWriteToken("w141-actor-avail");

            mockMvc.perform(put("/api/v1/actors/" + otherActorId + "/availability")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ActorAvailabilityRequestDTO.builder()
                                    .days("Mon-Fri").from("08:00").to("16:00").tz("Europe/Bratislava")
                                    .build())))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("updating a foreign actor through the registry is 403 — checkOwnership's role branch")
        void foreignActorUpdateRefused() throws Exception {
            String token = readWriteToken("w141-actor-update");

            mockMvc.perform(put("/api/v1/actors/" + otherActorId)
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"displayName\":\"renamed by a token\"}"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("the actor's own human owner still writes its schedule — owner branch untouched")
        void ownerStillWrites() throws Exception {
            mockMvc.perform(put("/api/v1/actors/" + otherActorId + "/availability")
                            .header("Authorization", bearer(ownerJwt()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ActorAvailabilityRequestDTO.builder()
                                    .days("Mon-Fri").from("08:00").to("16:00").tz("Europe/Bratislava")
                                    .build())))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("a human ADMIN session still writes any actor — the session is the identity")
        void humanAdminStillWrites() throws Exception {
            mockMvc.perform(put("/api/v1/actors/" + otherActorId + "/availability")
                            .header("Authorization", bearer(adminJwt()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ActorAvailabilityRequestDTO.builder()
                                    .days("Mon-Fri").from("09:00").to("17:00").tz("Europe/Bratislava")
                                    .build())))
                    .andExpect(status().isOk());
        }
    }

    // ── The regression: private-project visibility ────────────────────────────

    @Nested
    @DisplayName("visibility: an ADMIN-owned read token no longer sees foreign private projects")
    class VisibilityRefused {

        @Test
        @DisplayName("GET of a foreign private project is 404 — before the fix the role branch answered 200")
        void foreignPrivateProjectHidden() throws Exception {
            // The project API addresses projects by slug; the id only builds the fixture.
            String slug = projectService.createProject(
                    ProjectCreateDTO.builder()
                            .name("W141 private")
                            .visibility(Project.VISIBILITY_PRIVATE)
                            .build(),
                    OWNER_USER).getSlug();
            String token = issueAdminOwnedToken("w141-visibility", List.of("read"), null);

            mockMvc.perform(get("/api/v1/projects/" + slug)
                            .header("Authorization", bearer(token)))
                    .andExpect(status().isNotFound());

            // The human ADMIN session still sees it — the tightening is about the
            // credential, not about the account.
            mockMvc.perform(get("/api/v1/projects/" + slug)
                            .header("Authorization", bearer(adminJwt())))
                    .andExpect(status().isOk());
        }
    }

    // ── Positive controls: the ladder and the session are untouched ───────────

    @Nested
    @DisplayName("what must stay open, stays open")
    class PositiveControls {

        @Test
        @DisplayName("an admin-scope token of the ADMIN owner is served on the ledger — via the scope ladder")
        void adminScopeTokenServed() throws Exception {
            String token = issueAdminOwnedToken("w141-admin-scope",
                    List.of("read", "write", "admin"), null);

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY)
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                    .key(RESOURCE_KEY).name("renamed by admin scope").capacity(3).build())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.name").value("renamed by admin scope"));
        }

        @Test
        @DisplayName("an admin:resources token of the ADMIN owner is served on the family — WIKI4AI-140 unchanged")
        void adminResourcesTokenServed() throws Exception {
            String token = issueAdminOwnedToken("w141-family",
                    List.of("read", "write", "admin:resources"), agentActorId);

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/availability")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(availabilityBody()))
                    .andExpect(status().isOk());

            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY + "/actions")
                            .header("Authorization", bearer(token))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(actionsBody()))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("the human ADMIN session is served on every gate this class probes")
        void humanAdminServed() throws Exception {
            mockMvc.perform(put("/api/v1/resources/" + RESOURCE_KEY)
                            .header("Authorization", bearer(adminJwt()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                    .key(RESOURCE_KEY).name("renamed by session").capacity(2).build())))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/v1/resources/" + RESOURCE_KEY + "/override")
                            .header("Authorization", bearer(adminJwt()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(overrideBody()))
                    .andExpect(status().isCreated());
        }
    }
}
