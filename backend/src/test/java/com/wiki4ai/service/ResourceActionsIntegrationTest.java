package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ResourceActionRequestDTO;
import com.wiki4ai.dto.ResourceActionsRequestDTO;
import com.wiki4ai.dto.ResourceAvailabilityRequestDTO;
import com.wiki4ai.dto.ResourceOverrideRequestDTO;
import com.wiki4ai.dto.ResourceRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Resource;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ResourceActionRepository;
import com.wiki4ai.repository.ResourceAvailabilityRepository;
import com.wiki4ai.repository.ResourceOverrideRepository;
import com.wiki4ai.repository.ResourceRepository;
import com.wiki4ai.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-251 MR2 over the real HTTP stack: the declared actions of a resource and the
 * sweep an adapter polls, against H2, through the real {@link ResourceActionService},
 * {@link ResourceController} and {@link RequestActorResolver}.
 *
 * <p>MockMvc runs with {@code addFilters = false}, so the authentication under test is the
 * one this class installs — the same shape {@code JwtAuthenticationFilter} produces for a
 * {@code w4a_} token. The schedule arithmetic itself is pinned in
 * {@link ResourceScheduleCalculatorTest} and its boundary half in
 * {@link ResourceScheduleBoundaryTest}; what is pinned here is the contract around it:
 * the per-kind validation and its loud 400s, the access rule, the ±2 minute window of
 * {@code due-actions} at its exact edges, and that nothing in this feature ever executes
 * anything.
 *
 * <p>Not {@code @DirtiesContext} (SPEC rule 5b): the schema of the whole suite lives in one
 * shared in-memory database, so isolation is by rows, in {@code cleanState()}, before and
 * after every test.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-251 MR2: declared actions and the due-actions sweep")
class ResourceActionsIntegrationTest {

    private static final String ADMIN = "act251_admin";
    private static final String USER = "act251_user";

    private static final ZoneId BRATISLAVA = ZoneId.of("Europe/Bratislava");

    /**
     * Monday 2026-11-23, 10:00 in Europe/Bratislava (09:00 UTC).
     *
     * <p>The sweep is a question about "right now", so the instant has to be pinned as
     * hard as MR1 pinned it for the schedule: a fixture that opened a window "around the
     * time the suite runs" would be inside the ±2 minute net at 09:00 and outside it at
     * 09:05, and the test would be about the clock of the runner. Every fixture below is
     * written in UTC against this instant, so the arithmetic is readable and the suite is
     * reproducible.
     */
    private static final Instant FIXED_NOW = Instant.parse("2026-11-23T09:00:00Z");

    /** The clock the service is given; the fixtures use the same instant, so both agree. */
    @MockBean
    private Clock clock;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ResourceRepository resourceRepository;

    // Field names matter here: SharedTableStateScanner maps a repository field name to a
    // table name, which is what makes `DELETE FROM resource_actions` in cleanState() count
    // as the clear that justifies asserting a table total.
    @Autowired
    private ResourceActionRepository resourceActionRepository;

    @Autowired
    private ResourceAvailabilityRepository resourceAvailabilityRepository;

    @Autowired
    private ResourceOverrideRepository resourceOverrideRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    // ── fixtures ──────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() {
        given(clock.instant()).willReturn(FIXED_NOW);
        given(clock.getZone()).willReturn(BRATISLAVA);
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(ADMIN, Role.ADMIN);
        saveUser(USER, Role.USER);
        saveActor("act251-admin-agent", ADMIN);
        saveActor("act251-user-agent", USER);
        // WIKI4AI-141: the fixture caller writes the ledger/schedule/actions; that no
        // longer rides the account's ADMIN role — it carries the family's own rung.
        authenticate(ADMIN, actorId("act251-admin-agent"),
                List.of("read", "write", "admin:resources"));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children before parents: actions, overrides, availability, resources, actors, users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM resource_actions");
        jdbcTemplate.execute("DELETE FROM resource_overrides");
        jdbcTemplate.execute("DELETE FROM resource_availability");
        jdbcTemplate.execute("DELETE FROM reservations");
        jdbcTemplate.execute("DELETE FROM resources");
        actorRepository.deleteAll();
        for (String username : List.of(ADMIN, USER)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
    }

    private User saveUser(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(role);
        return userRepository.save(user);
    }

    private Actor saveActor(String handle, String ownerUsername) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setOwnerUserId(userIdOf(ownerUsername));
        return actorRepository.save(actor);
    }

    private Long userIdOf(String username) {
        return userRepository.findByUsername(username).orElseThrow().getId();
    }

    private Long actorId(String handle) {
        return actorRepository.findByHandle(handle).orElseThrow().getId();
    }

    private void authenticate(String username, Long actorId, List<String> scopes) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L, userIdOf(username),
                actorId, scopes));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private String createResource(String key) throws Exception {
        mockMvc.perform(post("/api/v1/resources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                .key(key)
                                .name("Resource " + key)
                                .capacity(2)
                                .build())))
                .andExpect(status().isCreated());
        return key;
    }

    private MvcResult putActions(String key, ResourceActionsRequestDTO body) throws Exception {
        return mockMvc.perform(put("/api/v1/resources/" + key + "/actions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    /** One edge, written the way a caller writes it: kind plus payload. */
    private ResourceActionRequestDTO edge(String kind, Map<String, Object> payload) {
        return ResourceActionRequestDTO.builder().kind(kind).payload(payload).build();
    }

    private MvcResult getActions(String key) throws Exception {
        return mockMvc.perform(get("/api/v1/resources/" + key + "/actions")).andReturn();
    }

    private MvcResult getDueActions(String query) throws Exception {
        return mockMvc.perform(get("/api/v1/resources/due-actions"
                + (query == null || query.isBlank() ? "" : "?" + query))).andReturn();
    }

    /**
     * A window whose open edge is at {@code openUtc} and whose close edge is one minute
     * later, in UTC, every day. Written in UTC because the sweep is asserted in UTC and a
     * zone that observes DST would make the fixture mean something else in March.
     */
    private void window(String key, String openUtc, String closeUtc) throws Exception {
        mockMvc.perform(put("/api/v1/resources/" + key + "/availability")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                ResourceAvailabilityRequestDTO.builder()
                                        .days("Mon-Sun").from(openUtc).to(closeUtc)
                                        .tz("UTC").build())))
                .andExpect(status().isOk());
    }

    private void declareWol(String key, String mac) throws Exception {
        putActions(key, ResourceActionsRequestDTO.builder()
                .onStart(edge("wol", Map.of("mac", mac))).build())
                .getResponse();
    }

    /** The pinned now, as the ISO instant the {@code now} parameter takes. */
    private String nowUtc() {
        return FIXED_NOW.toString();
    }

    /**
     * The response body as the server wrote it. Explicit UTF-8, because the JVM default
     * here is the POSIX charset and a Slovak message read through it comes back as "?dr?ba"
     * — a test failure about an encoding, not about the API.
     */
    private String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    // ── GET /api/v1/resources/{key}/actions ───────────────────────────────────

    @Nested
    @DisplayName("GET actions")
    class GetActions {

        @Test
        void noActionDeclaredIsAStateAndNotAMissingResource() throws Exception {
            String key = createResource("act-none");
            mockMvc.perform(get("/api/v1/resources/" + key + "/actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.resourceKey").value(key))
                    .andExpect(jsonPath("$.onStart").doesNotExist())
                    .andExpect(jsonPath("$.onStop").doesNotExist());
        }

        @Test
        void unknownKeyIsFourOhFour() throws Exception {
            mockMvc.perform(get("/api/v1/resources/act-does-not-exist/actions"))
                    .andExpect(status().isNotFound());
        }

        @Test
        void anyAuthenticatedCallerReadsTheDeclarationBecauseTheAdapterIsNotAnAdmin()
                throws Exception {
            String key = createResource("act-read");
            declareWol(key, "aa:bb:cc:dd:ee:ff");
            authenticate(USER, actorId("act251-user-agent"), List.of("read"));
            mockMvc.perform(get("/api/v1/resources/" + key + "/actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.onStart.kind").value("wol"));
        }
    }

    // ── PUT /api/v1/resources/{key}/actions ───────────────────────────────────

    @Nested
    @DisplayName("PUT actions: the write, and the validation that makes it loud")
    class PutActions {

        @Test
        void aWolActionIsStoredWithItsMacNormalised() throws Exception {
            String key = createResource("act-wol");
            mockMvc.perform(put("/api/v1/resources/" + key + "/actions")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ResourceActionsRequestDTO.builder()
                                            .onStart(edge("wol",
                                                    Map.of("mac", "aa:bb:cc:dd:ee:ff")))
                                            .build())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.onStart.kind").value("wol"))
                    .andExpect(jsonPath("$.onStart.direction").value("start"))
                    .andExpect(jsonPath("$.onStart.payload.mac").value("AA:BB:CC:DD:EE:FF"))
                    .andExpect(jsonPath("$.onStart.createdAtUtc").exists());
        }

        @Test
        void bothEdgesAreDeclaredInOneCall() throws Exception {
            String key = createResource("act-both");
            mockMvc.perform(put("/api/v1/resources/" + key + "/actions")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ResourceActionsRequestDTO.builder()
                                            .onStart(edge("wol",
                                                    Map.of("mac", "AA:BB:CC:DD:EE:FF")))
                                            .onStop(edge("webhook", Map.of(
                                                    "url", "https://keeper.local/night-off")))
                                            .build())))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.onStart.kind").value("wol"))
                    .andExpect(jsonPath("$.onStop.kind").value("webhook"))
                    .andExpect(jsonPath("$.onStop.payload.url")
                            .value("https://keeper.local/night-off"));
            assertThat(resourceActionRepository
                    .findByResourceIdOrderByDirectionAsc(
                            resourceRepository.findByKey(key).orElseThrow().getId()))
                    .as("one row per declared edge, and never two for one edge")
                    .hasSize(2);
        }

        @Test
        void aDirectionTheBodyOmitsIsRemovedBecauseThisIsNotAPatch() throws Exception {
            String key = createResource("act-replace");
            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", "AA:BB:CC:DD:EE:FF")))
                    .onStop(edge("command", Map.of("host", "night.local", "cmd", "poweroff")))
                    .build()).getResponse();
            assertThat(resourceActionRepository
                    .findByResourceIdOrderByDirectionAsc(
                            resourceRepository.findByKey(key).orElseThrow().getId()))
                    .hasSize(2);

            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", "11:22:33:44:55:66")))
                    .build())
                    .getResponse();

            mockMvc.perform(get("/api/v1/resources/" + key + "/actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.onStart.payload.mac").value("11:22:33:44:55:66"))
                    .andExpect(jsonPath("$.onStop").doesNotExist());
            // A patch would have left the old on_stop in place, and an adapter cannot tell
            // "still wanted" from "forgotten" — so the row is gone, not marked.
            assertThat(resourceActionRepository
                    .findByResourceIdOrderByDirectionAsc(
                            resourceRepository.findByKey(key).orElseThrow().getId()))
                    .hasSize(1);
        }

        @Test
        void anUnknownKindIsRefusedAndNamesTheThreeThatExist() throws Exception {
            String key = createResource("act-kind");
            MvcResult result = putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("ssh", Map.of("host", "x", "cmd", "wake")))
                    .build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("wol").contains("command").contains("webhook")
                    .contains("ssh");
            assertThat(resourceActionRepository.count())
                    .as("a refused write stores nothing")
                    .isZero();
        }

        @Test
        void aMacThatIsNotAMacIsRefusedAndSaysWhatWasExpected() throws Exception {
            String key = createResource("act-mac");
            MvcResult result = putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", "aabbccddeeff")))
                    .build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("payload.mac").contains("AA:BB:CC:DD:EE:FF");
        }

        @Test
        void aCommandWithoutCmdIsRefusedAndNamesTheMissingKey() throws Exception {
            String key = createResource("act-cmd");
            MvcResult result = putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("command", Map.of("host", "night.local")))
                    .build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("cmd");
        }

        @Test
        void aWebhookUrlOfAnotherSchemeIsRefused() throws Exception {
            // The payload is never executed here, but a scheme that is not http(s) is a
            // row whose author meant something this deployment cannot publish at all.
            String key = createResource("act-url");
            MvcResult result = putActions(key, ResourceActionsRequestDTO.builder()
                    .onStop(edge("webhook", Map.of("url", "ftp://keeper.local/off")))
                    .build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("payload.url").contains("http");
        }

        @Test
        void aPayloadKeyTheKindDoesNotUseIsRefusedRatherThanIgnored() throws Exception {
            // Silently dropping `{"mac": "...", "wake_on_lan": true}` would store a
            // declaration that looks configured and does nothing when the adapter reads it.
            String key = createResource("act-extra");
            MvcResult result = putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", "AA:BB:CC:DD:EE:FF", "broadcast", true)))
                    .build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("broadcast");
        }

        @Test
        void anEmptyPayloadIsRefusedBecauseKindWithoutPayloadIsAHalfAStatement()
                throws Exception {
            String key = createResource("act-empty");
            MvcResult result = putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of()))
                    .build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("payload");
        }

        @Test
        void aNonStringPayloadValueIsRefused() throws Exception {
            String key = createResource("act-type");
            MvcResult result = putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", 42)))
                    .build());
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("string");
        }

        @Test
        void writingAsANonAdminIsRefusedAndReadingIsNot() throws Exception {
            String key = createResource("act-acl");
            authenticate(USER, actorId("act251-user-agent"), List.of("read", "write"));
            MvcResult refused = putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", "AA:BB:CC:DD:EE:FF")))
                    .build());
            assertThat(refused.getResponse().getStatus()).isEqualTo(403);
            assertThat(resourceActionRepository.count()).isZero();

            mockMvc.perform(get("/api/v1/resources/" + key + "/actions"))
                    .andExpect(status().isOk());
        }

        @Test
        void anAdminScopeTokenWritesWhereAPlainTokenMayNot() throws Exception {
            String key = createResource("act-scope");
            authenticate(USER, actorId("act251-user-agent"), List.of("read", "admin"));
            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", "AA:BB:CC:DD:EE:FF")))
                    .build())
                    .getResponse();
            mockMvc.perform(get("/api/v1/resources/" + key + "/actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.onStart.kind").value("wol"));
        }

        @Test
        void unknownResourceKeyIsFourOhFourOnTheWriteToo() throws Exception {
            MvcResult result = putActions("act-nope", ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", "AA:BB:CC:DD:EE:FF")))
                    .build());
            assertThat(result.getResponse().getStatus()).isEqualTo(404);
        }
    }

    // ── GET /api/v1/resources/due-actions ─────────────────────────────────────

    @Nested
    @DisplayName("GET /api/v1/resources/due-actions: the ±2 minute net, at its edges")
    class DueActions {

        @Test
        void aBoundaryExactlyAtNowIsReportedAsOnStart() throws Exception {
            String key = createResource("due-at-now");
            window(key, "09:00", "09:01");
            declareWol(key, "AA:BB:CC:DD:EE:FF");

            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.nowUtc").value(FIXED_NOW.toString()))
                    .andExpect(jsonPath("$.windowMinutes").value(2))
                    .andExpect(jsonPath("$.actions[0].resourceKey").value(key))
                    .andExpect(jsonPath("$.actions[0].action").value("on_start"))
                    .andExpect(jsonPath("$.actions[0].kind").value("wol"))
                    .andExpect(jsonPath("$.actions[0].payload.mac").value("AA:BB:CC:DD:EE:FF"))
                    .andExpect(jsonPath("$.actions[0].atUtc").value("2026-11-23T09:00:00Z"));
        }

        @Test
        void theOpenAndTheCloseEdgeOfOneWindowAreBothReportedWithTheirOwnAction()
                throws Exception {
            String key = createResource("due-both");
            window(key, "09:00", "09:01");
            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", "AA:BB:CC:DD:EE:FF")))
                    .onStop(edge("command", Map.of("host", "night.local", "cmd", "poweroff")))
                    .build()).getResponse();

            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.actions.length()").value(2))
                    .andExpect(jsonPath("$.actions[0].action").value("on_start"))
                    .andExpect(jsonPath("$.actions[1].action").value("on_stop"))
                    .andExpect(jsonPath("$.actions[1].kind").value("command"))
                    .andExpect(jsonPath("$.actions[1].atUtc").value("2026-11-23T09:01:00Z"));
        }

        @Test
        void aBoundaryExactlyTwoMinutesAheadIsInsideTheNet() throws Exception {
            String key = createResource("due-plus-edge");
            window(key, "09:02", "09:03");
            declareWol(key, "AA:BB:CC:DD:EE:FF");
            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(jsonPath("$.actions.length()").value(1));
        }

        @Test
        void aBoundaryOneSecondPastTheNetIsOutsideIt() throws Exception {
            String key = createResource("due-plus-over");
            window(key, "09:02:01", "09:03");
            declareWol(key, "AA:BB:CC:DD:EE:FF");
            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(jsonPath("$.actions.length()").value(0));
        }

        @Test
        void aBoundaryExactlyTwoMinutesBackIsStillReportedBecauseTheAdapterPolls()
                throws Exception {
            // The past half of the band is not a courtesy. An adapter polling every minute
            // and a boundary landing between two polls is the exact case the card names;
            // the row carries `at` so the adapter deduplicates on the boundary.
            String key = createResource("due-minus-edge");
            window(key, "08:57", "08:58");
            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("wol", Map.of("mac", "AA:BB:CC:DD:EE:FF")))
                    .onStop(edge("webhook", Map.of("url", "https://keeper.local/off")))
                    .build()).getResponse();
            // The open edge at 08:57 is already outside the net; the close at exactly
            // 08:58 is on its edge, and it is the boundary this test is about.
            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(jsonPath("$.actions.length()").value(1))
                    .andExpect(jsonPath("$.actions[0].action").value("on_stop"))
                    .andExpect(jsonPath("$.actions[0].kind").value("webhook"))
                    .andExpect(jsonPath("$.actions[0].atUtc").value("2026-11-23T08:58:00Z"));
        }

        @Test
        void aBoundaryOneSecondBeforeTheNetIsOutsideIt() throws Exception {
            String key = createResource("due-minus-over");
            window(key, "08:55", "08:57:59");
            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStop(edge("webhook", Map.of("url", "https://keeper.local/off")))
                    .build()).getResponse();
            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(jsonPath("$.actions.length()").value(0));
        }

        @Test
        void anEdgeWithNothingDeclaredContributesNothing() throws Exception {
            // A resource woken on open and left alone on close is a decision, not a gap.
            String key = createResource("due-one-edge");
            window(key, "09:00", "09:01");
            declareWol(key, "AA:BB:CC:DD:EE:FF");
            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(jsonPath("$.actions.length()").value(1))
                    .andExpect(jsonPath("$.actions[0].action").value("on_start"));
        }

        @Test
        void aResourceWithAnActionButNoScheduleContributesNothing() throws Exception {
            // No window means no edge, and "always available" has no open and no close to
            // act on. An honest empty answer, not a missing configuration.
            String key = createResource("due-no-schedule");
            declareWol(key, "AA:BB:CC:DD:EE:FF");
            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(jsonPath("$.actions.length()").value(0));
        }

        @Test
        void aBoundaryCreatedByAnOverrideIsReportedAndSaysSo() throws Exception {
            // The window is open all day; an 'off' override that starts inside the net is a
            // real close of the EFFECTIVE window, and the adapter must see it.
            String key = createResource("due-override");
            window(key, "00:00", "23:59:59");
            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStop(edge("command", Map.of("host", "night.local", "cmd", "poweroff")))
                    .build()).getResponse();
            mockMvc.perform(post("/api/v1/resources/" + key + "/override")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ResourceOverrideRequestDTO.builder()
                                            .from("2026-11-23T09:01:00Z")
                                            .to("2026-11-23T12:00:00Z")
                                            .mode("off")
                                            .note("maintenance")
                                            .build())))
                    .andExpect(status().isCreated());

            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(jsonPath("$.actions.length()").value(1))
                    .andExpect(jsonPath("$.actions[0].action").value("on_stop"))
                    .andExpect(jsonPath("$.actions[0].atUtc").value("2026-11-23T09:01:00Z"))
                    .andExpect(jsonPath("$.actions[0].source").value("override"))
                    .andExpect(jsonPath("$.actions[0].note").value("maintenance"));
        }

        @Test
        void theSweepSpansEveryResourceAndSortsByTheBoundary() throws Exception {
            String late = createResource("due-late");
            String early = createResource("due-early");
            window(late, "09:01", "09:02");
            window(early, "08:59", "09:00");
            declareWol(late, "AA:BB:CC:DD:EE:FF");
            declareWol(early, "11:22:33:44:55:66");

            // Only onStart is declared on either resource, so only the open edges are due:
            // an edge with nothing declared contributes nothing, and that is what keeps the
            // ordering assertion about the sweep rather than about the declaration.
            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(jsonPath("$.actions.length()").value(2))
                    .andExpect(jsonPath("$.actions[0].resourceKey").value(early))
                    .andExpect(jsonPath("$.actions[0].atUtc").value("2026-11-23T08:59:00Z"))
                    .andExpect(jsonPath("$.actions[1].resourceKey").value(late))
                    .andExpect(jsonPath("$.actions[1].atUtc").value("2026-11-23T09:01:00Z"));
        }

        @Test
        void theNowParameterMovesTheNetAndANaiveValueIsReadAsUtc() throws Exception {
            String key = createResource("due-param");
            window(key, "18:00", "18:01");
            declareWol(key, "AA:BB:CC:DD:EE:FF");

            mockMvc.perform(get("/api/v1/resources/due-actions")
                            .param("now", "2026-11-23T18:00:30Z"))
                    .andExpect(jsonPath("$.actions.length()").value(1));

            // Naive means UTC here: this query spans resources whose windows live in
            // different zones, so a local time would have to name one of them.
            mockMvc.perform(get("/api/v1/resources/due-actions")
                            .param("now", "2026-11-23T18:00:30"))
                    .andExpect(jsonPath("$.actions.length()").value(1))
                    .andExpect(jsonPath("$.nowUtc").value("2026-11-23T18:00:30Z"));
        }

        @Test
        void aNowThatIsNotAnInstantIsFourHundred() throws Exception {
            MvcResult result = getDueActions("now=yesterday");
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("now");
        }

        @Test
        void nothingDeclaredIsAnEmptyAnswerAndNotAnError() throws Exception {
            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.actions.length()").value(0))
                    .andExpect(jsonPath("$.nowUtc").value(FIXED_NOW.toString()));
        }

        @Test
        void theLiteralPathIsNotSwallowedByTheKeyPattern() throws Exception {
            // A resource literally named "due-actions" is the only way to find out whether
            // Spring prefers the literal segment over `{key}`. It does, whatever the
            // declaration order in the controller — and this is the assertion that says so.
            String key = createResource("due-actions");
            window(key, "09:00", "09:01");
            declareWol(key, "AA:BB:CC:DD:EE:FF");

            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.windowMinutes").value(2))
                    .andExpect(jsonPath("$.actions.length()").value(1))
                    .andExpect(jsonPath("$.actions[0].resourceKey").value("due-actions"))
                    .andExpect(jsonPath("$.resourceKey").doesNotExist());

            // The resource itself is still reachable by its key.
            mockMvc.perform(get("/api/v1/resources/due-actions/actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.resourceKey").value("due-actions"));
        }

        @Test
        void theSweepPublishesAndNothingHereExecutesAnything() throws Exception {
            // The card's rule stated as an assertion: the response is data. There is no
            // HTTP client, no SSH, no magic packet in this feature — a payload that names a
            // host is a string in a column, and the only thing this endpoint does with it
            // is hand it over.
            String key = createResource("due-publish");
            window(key, "09:00", "09:01");
            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStart(edge("command", Map.of("host", "does-not-exist.local",
                            "cmd", "true")))
                    .build()).getResponse();

            MvcResult result = getDueActions(null);
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(body(result))
                    .contains("\"host\":\"does-not-exist.local\"")
                    .contains("\"action\":\"on_start\"");
            assertThat(resourceActionRepository.count()).isEqualTo(1);
        }
    }

    // ── GET /api/v1/resources/due-actions?since=… ─────────────────────────────

    /**
     * WIKI4AI-257: the band is computed, so a caller that polls less often than the band
     * is wide can be handed an honest empty answer about a boundary it was never shown.
     *
     * <p>A ±2 minute net is four minutes wide. A timer every five minutes therefore leaves
     * a gap, and a boundary inside that gap is never offered to anyone — no error, no log,
     * just a machine that did not power off. {@code since} moves the lower bound of the
     * sweep back to the caller's previous run; the cap keeps a stale cursor from costing
     * unbounded schedule arithmetic, and the answer admits when the cap bit. These tests
     * pin all four behaviours at the HTTP edge; the adapter's own acceptance test is in
     * {@code adapters/resource-actions/tests/test_adapter.py}.
     */
    @Nested
    @DisplayName("GET due-actions?since: the band an adapter actually swept")
    class DueActionsLookback {

        @Test
        @DisplayName("a boundary in the gap between two five-minute runs is caught by since")
        void aBoundaryInTheGapBetweenTwoRunsIsCaughtOnlyBySince() throws Exception {
            // The card's acceptance at the REST edge. A window closing at 09:02:30 and an
            // adapter polling at 09:00 and at 09:05: the nets are [08:58,09:02] and
            // [09:03,09:07], so the boundary is in neither and the power-off simply never
            // happens — silently, because an empty list is a valid answer.
            String key = createResource("gap-257");
            window(key, "08:00", "09:02:30");
            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStop(edge("command", Map.of("host", "herne-207", "cmd", "night-off")))
                    .build()).getResponse();

            assertThat(body(getDueActions("now=2026-11-23T09:00:00Z"))).doesNotContain("night-off");
            assertThat(body(getDueActions("now=2026-11-23T09:05:00Z"))).doesNotContain("night-off");

            // The second run asks from the instant the first one was answered for.
            // Band fields are asserted in both forms on purpose: the naive one is the
            // TIMESTAMP convention every existing field on this API uses, the `…Utc` twin
            // is what a consumer should actually read (WIKI4AI-221).
            mockMvc.perform(get("/api/v1/resources/due-actions")
                            .param("now", "2026-11-23T09:05:00Z")
                            .param("since", "2026-11-23T09:00:00Z"))
                    .andExpect(jsonPath("$.actions.length()").value(1))
                    .andExpect(jsonPath("$.actions[0].action").value("on_stop"))
                    .andExpect(jsonPath("$.actions[0].atUtc").value("2026-11-23T09:02:30Z"))
                    .andExpect(jsonPath("$.windowStart").value("2026-11-23T09:00:00"))
                    .andExpect(jsonPath("$.windowEnd").value("2026-11-23T09:07:00"))
                    .andExpect(jsonPath("$.windowStartUtc").value("2026-11-23T09:00:00Z"))
                    .andExpect(jsonPath("$.windowEndUtc").value("2026-11-23T09:07:00Z"))
                    .andExpect(jsonPath("$.sinceCapped").value(false));
        }

        @Test
        @DisplayName("the sweep names the band it swept, even when it is empty")
        void theSweepNamesTheBandItSweptEvenWhenItIsEmpty() throws Exception {
            // Without windowStart/windowEnd "nothing was due" and "you were not shown it"
            // are the same bytes. They must not be.
            mockMvc.perform(get("/api/v1/resources/due-actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.actions.length()").value(0))
                    .andExpect(jsonPath("$.windowStart").value("2026-11-23T08:58:00"))
                    .andExpect(jsonPath("$.windowEnd").value("2026-11-23T09:02:00"))
                    .andExpect(jsonPath("$.windowStartUtc").value("2026-11-23T08:58:00Z"))
                    .andExpect(jsonPath("$.windowEndUtc").value("2026-11-23T09:02:00Z"))
                    .andExpect(jsonPath("$.sinceCapped").value(nullValue()));
        }

        @Test
        @DisplayName("a cursor older than the lookback cap is clamped and the answer says so")
        void aCursorOlderThanTheCapIsClampedAndAnnounced() throws Exception {
            String key = createResource("cap-257");
            window(key, "08:29", "08:30");
            putActions(key, ResourceActionsRequestDTO.builder()
                    .onStop(edge("webhook", Map.of("url", "https://keeper.local/off")))
                    .build()).getResponse();

            // Three readings of the same boundary, because "the clamp bit" and "the
            // boundary was lost" are different claims and the answer must be able to say
            // them separately.
            //
            // (1) a cursor inside the cap: nothing was clamped.
            mockMvc.perform(get("/api/v1/resources/due-actions")
                            .param("now", "2026-11-23T08:40:00Z")
                            .param("since", "2026-11-23T08:28:00Z"))
                    .andExpect(jsonPath("$.actions.length()").value(1))
                    .andExpect(jsonPath("$.actions[0].atUtc").value("2026-11-23T08:30:00Z"))
                    .andExpect(jsonPath("$.windowStart").value("2026-11-23T08:28:00"))
                    .andExpect(jsonPath("$.sinceCapped").value(false));

            // (2) the clamp bites — the sweep started at now-15min, not at the asked 08:00 —
            // and the boundary is still inside. Capped is not the same as dropped.
            mockMvc.perform(get("/api/v1/resources/due-actions")
                            .param("now", "2026-11-23T08:40:00Z")
                            .param("since", "2026-11-23T08:00:00Z"))
                    .andExpect(jsonPath("$.actions.length()").value(1))
                    .andExpect(jsonPath("$.actions[0].atUtc").value("2026-11-23T08:30:00Z"))
                    .andExpect(jsonPath("$.windowStart").value("2026-11-23T08:25:00"))
                    .andExpect(jsonPath("$.windowStartUtc").value("2026-11-23T08:25:00Z"))
                    .andExpect(jsonPath("$.sinceCapped").value(true));

            // (3) asked an hour later, the same cursor is beyond the cap and the boundary is
            // genuinely out of reach. The answer says so (windowStart 08:45, sinceCapped
            // true) instead of pretending the past was swept — that is the whole point of
            // publishing the band.
            mockMvc.perform(get("/api/v1/resources/due-actions")
                            .param("now", "2026-11-23T09:00:00Z")
                            .param("since", "2026-11-23T08:00:00Z"))
                    .andExpect(jsonPath("$.actions.length()").value(0))
                    .andExpect(jsonPath("$.windowStart").value("2026-11-23T08:45:00"))
                    .andExpect(jsonPath("$.windowStartUtc").value("2026-11-23T08:45:00Z"))
                    .andExpect(jsonPath("$.sinceCapped").value(true));
        }

        @Test
        @DisplayName("since widens the band backwards only — the future edge does not move")
        void sinceWidensBackwardsOnly() throws Exception {
            // A lookback is a memory, not an oracle: it cannot make the sweep see further
            // ahead, and a caller must not be able to ask for a boundary that has not
            // happened yet by pretending its last run was long ago.
            String key = createResource("forward-257");
            window(key, "09:02:30", "09:03:30");
            declareWol(key, "AA:BB:CC:DD:EE:FF");

            mockMvc.perform(get("/api/v1/resources/due-actions")
                            .param("now", "2026-11-23T09:00:00Z")
                            .param("since", "2026-11-23T08:50:00Z"))
                    .andExpect(jsonPath("$.windowStart").value("2026-11-23T08:50:00"))
                    .andExpect(jsonPath("$.windowStartUtc").value("2026-11-23T08:50:00Z"))
                    .andExpect(jsonPath("$.windowEnd").value("2026-11-23T09:02:00"))
                    .andExpect(jsonPath("$.actions.length()").value(0));
        }

        @Test
        @DisplayName("a since in the future is refused, and says it is a clock disagreement")
        void aSinceInTheFutureIsRefusedAndExplainsWhy() throws Exception {
            // A state.json timestamp ahead of the server's clock is a host whose clock
            // runs fast. The fix is the clock, not a band that reaches into next hour.
            MvcResult result = getDueActions(
                    "now=2026-11-23T09:00:00Z&since=2026-11-23T09:30:00Z");
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("since").contains("after now");
        }

        @Test
        @DisplayName("a since that is not an instant is a 400 naming the parameter")
        void aSinceThatIsNotAnInstantIsFourHundred() throws Exception {
            MvcResult result = getDueActions("since=vcera");
            assertThat(result.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(result)).contains("since");
        }

        @Test
        @DisplayName("an empty since means no lookback, not an error")
        void anEmptySinceIsNoLookback() throws Exception {
            // REST convention: an empty query value is no filter. The MCP tool is stricter
            // (an empty argument there is a missing value, not an absent one) — this pins
            // the difference so neither surface drifts into the other's meaning.
            mockMvc.perform(get("/api/v1/resources/due-actions").param("since", ""))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.windowStart").value("2026-11-23T08:58:00"))
                    .andExpect(jsonPath("$.sinceCapped").value(nullValue()));
        }
    }
}
