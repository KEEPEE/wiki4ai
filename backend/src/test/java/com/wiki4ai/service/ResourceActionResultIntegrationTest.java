package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ResourceActionResultRequestDTO;
import com.wiki4ai.dto.ResourceActionRequestDTO;
import com.wiki4ai.dto.ResourceActionsRequestDTO;
import com.wiki4ai.dto.ResourceRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ResourceActionRepository;
import com.wiki4ai.repository.ResourceActionResultRepository;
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
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-251 part E over the real HTTP stack: what an adapter reports back, against H2,
 * through the real {@link ResourceActionResultService}, {@link ResourceController} and
 * {@link RequestActorResolver}.
 *
 * <p>MockMvc runs with {@code addFilters = false}, so the authentication under test is the
 * one this class installs — the same shape {@code JwtAuthenticationFilter} produces for a
 * {@code w4a_} token. What is pinned here is the contract, not the arithmetic: the closed
 * vocabularies and their loud 400s, the access rule that is deliberately <em>not</em> the
 * declaration's rule, the round-trip of a report through GET, the limit of that read, and
 * — the one assertion that matters most in this file — that accepting a report changes
 * nothing else.
 *
 * <p>Not {@code @DirtiesContext} (SPEC rule 5b): the schema of the whole suite lives in one
 * shared in-memory database, so isolation is by rows, in {@code cleanState()}, before and
 * after every test.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-251 E: an adapter reports what it did; wiki records it and acts on nothing")
class ResourceActionResultIntegrationTest {

    private static final String ADMIN = "ar251_admin";
    private static final String USER = "ar251_user";

    /** The boundary of a report, as the due-actions row would have published it. */
    private static final String BOUNDARY = "2026-11-23T20:30:00Z";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ResourceRepository resourceRepository;

    // Field names matter here: SharedTableStateScanner maps a repository field name to a
    // table name, which is what makes `DELETE FROM resource_action_results` in cleanState()
    // count as the clear that justifies asserting a table total.
    @Autowired
    private ResourceActionResultRepository resourceActionResultRepository;

    @Autowired
    private ResourceActionRepository resourceActionRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    // ── fixtures ──────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(ADMIN, Role.ADMIN);
        saveUser(USER, Role.USER);
        saveActor("ar251-admin-agent", ADMIN);
        saveActor("ar251-user-agent", USER);
        // WIKI4AI-141: the fixture caller declares actions on the resource; that no
        // longer rides the account's ADMIN role — it carries the family's own rung.
        authenticate(ADMIN, actorId("ar251-admin-agent"),
                List.of("read", "write", "admin:resources"));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children before parents: results, actions, resources, actors, users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM resource_action_results");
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

    private ResourceActionResultRequestDTO.ResourceActionResultRequestDTOBuilder report() {
        return ResourceActionResultRequestDTO.builder()
                .action("on_stop").kind("command").at(BOUNDARY).status("ok")
                .detail("'night-off' exited 0").adapter("herne-207");
    }

    private MvcResult postResult(String key, ResourceActionResultRequestDTO body) throws Exception {
        return mockMvc.perform(post("/api/v1/resources/" + key + "/action-results")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    private MvcResult getResults(String key, String query) throws Exception {
        return mockMvc.perform(get("/api/v1/resources/" + key + "/action-results"
                + (query == null || query.isBlank() ? "" : "?" + query))).andReturn();
    }

    /** The response body as the server wrote it, explicitly UTF-8 (see MR2's note). */
    private String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    // ── the write ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("POST /resources/{key}/action-results")
    class Report {

        @Test
        void aReportIsStoredAndReturnedWithItsId() throws Exception {
            String key = createResource("ar-store");
            MvcResult created = postResult(key, report().build());

            assertThat(created.getResponse().getStatus()).isEqualTo(201);
            assertThat(resourceActionResultRepository.count()).isEqualTo(1);
            mockMvc.perform(get("/api/v1/resources/" + key + "/action-results"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].resourceKey").value(key))
                    .andExpect(jsonPath("$[0].action").value("on_stop"))
                    .andExpect(jsonPath("$[0].kind").value("command"))
                    .andExpect(jsonPath("$[0].status").value("ok"))
                    .andExpect(jsonPath("$[0].adapter").value("herne-207"));
        }

        @Test
        void theResponseCarriesBothInstantsBecauseBoundaryAndReceiptAreDifferentThings()
                throws Exception {
            String key = createResource("ar-instants");
            MvcResult created = postResult(key, report().build());

            assertThat(body(created))
                    .contains("\"at\":\"2026-11-23T20:30:00\"")
                    .contains("\"atUtc\":\"2026-11-23T20:30:00Z\"")
                    .contains("\"createdAt\"")
                    .contains("\"createdAtUtc\"");
        }

        @Test
        void theApiWordForTheEdgeIsStoredAsTheDatabaseWordOfTheDeclaration() throws Exception {
            // The report speaks `on_stop` because that is the word due-actions published;
            // the column holds `stop` because that is the word resource_actions holds.
            // One translation, in one place — a second spelling is how the two drift.
            String key = createResource("ar-word");
            MvcResult created = postResult(key, report().build());
            assertThat(body(created)).contains("\"action\":\"on_stop\"");

            String stored = jdbcTemplate.queryForObject(
                    "SELECT direction FROM resource_action_results", String.class);
            assertThat(stored).isEqualTo("stop");
        }

        @Test
        void aNaiveBoundaryIsReadAsUtcBecauseTheAdapterIsNotInTheResourcesZone() throws Exception {
            String key = createResource("ar-naive");
            postResult(key, report().at("2026-11-23T20:30:00").build());

            assertThat(jdbcTemplate.queryForObject(
                    "SELECT boundary_at FROM resource_action_results", String.class))
                    .startsWith("2026-11-23 20:30:00");
        }

        @Test
        void anUnknownStatusIsRefusedAndTheFourValuesAreNamedInTheAnswer() throws Exception {
            // 'done' is the word an agent reaches for first. The 400 has to teach the
            // vocabulary in one round-trip, and `skipped_allowlist` is the value it could
            // never guess.
            String key = createResource("ar-status");
            MvcResult refused = postResult(key, report().status("done").build());

            assertThat(refused.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(refused))
                    .contains("skipped_allowlist")
                    .contains("skipped_duplicate");
            assertThat(resourceActionResultRepository.count()).isZero();
        }

        @Test
        void anUnknownKindIsRefusedBecauseAKindWithoutAnAdapterRuleIsTheBugThisFeatureHas()
                throws Exception {
            String key = createResource("ar-kind");
            MvcResult refused = postResult(key, report().kind("ssh").build());

            assertThat(refused.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(refused)).contains("wol").contains("webhook");
            assertThat(resourceActionResultRepository.count()).isZero();
        }

        @Test
        void anUnknownEdgeIsRefused() throws Exception {
            String key = createResource("ar-edge");
            MvcResult refused = postResult(key, report().action("on_boot").build());

            assertThat(refused.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(refused)).contains("on_start").contains("on_stop");
        }

        @Test
        void aBoundaryThatIsNotADateIsRefused() throws Exception {
            String key = createResource("ar-at");
            MvcResult refused = postResult(key, report().at("včera večer").build());

            assertThat(refused.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(refused)).contains("at");
        }

        @Test
        void aMissingBoundaryIsRefusedBecauseItIsTheIdentityOfTheEvent() throws Exception {
            String key = createResource("ar-at-missing");
            MvcResult refused = postResult(key, report().at(null).build());

            assertThat(refused.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(refused)).contains("at");
        }

        @Test
        void aDetailLongerThanTheColumnIsRefusedRatherThanCutOff() throws Exception {
            // The adapter truncates before posting; this refuses rather than silently
            // storing the first 500 characters of a sentence nobody finishes reading.
            String key = createResource("ar-detail");
            MvcResult refused = postResult(key, report().detail("x".repeat(501)).build());

            assertThat(refused.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(refused)).contains("500");
            assertThat(resourceActionResultRepository.count()).isZero();
        }

        @Test
        void detailAndAdapterAreOptionalBecauseTheVocabularyIsWhatMustBeThere() throws Exception {
            String key = createResource("ar-minimal");
            MvcResult created = postResult(key, ResourceActionResultRequestDTO.builder()
                    .action("on_start").kind("wol").at(BOUNDARY).status("ok").build());

            assertThat(created.getResponse().getStatus()).isEqualTo(201);
            assertThat(body(created)).contains("\"detail\":null");
        }

        @Test
        void anUnknownResourceKeyIs404() throws Exception {
            MvcResult refused = postResult("ar-nope", report().build());
            assertThat(refused.getResponse().getStatus()).isEqualTo(404);
        }

        @Test
        void theAdapterIsNotAnAdminAndStillReports() throws Exception {
            // The asymmetry of this feature, pinned. The declaration is admin-only because
            // it decides what happens to a machine; a report is written by the adapter,
            // which holds an ordinary token. The same rule on both would silence the only
            // component that knows what happened on its host.
            String key = createResource("ar-acl");
            authenticate(USER, actorId("ar251-user-agent"), List.of("read"));

            MvcResult accepted = postResult(key, report().build());
            assertThat(accepted.getResponse().getStatus()).isEqualTo(201);
            assertThat(resourceActionResultRepository.count()).isEqualTo(1);
        }

        @Test
        void oneBoundaryMayBeReportedTwiceAndBothRowsSurvive() throws Exception {
            // The adapter polls every five minutes and the window is ±2 minutes, so the
            // second row is the dedup being visible. There is no UNIQUE key here and this
            // test is what keeps it that way.
            String key = createResource("ar-twice");
            assertThat(postResult(key, report().build()).getResponse().getStatus())
                    .isEqualTo(201);
            assertThat(postResult(key, report().status("skipped_duplicate")
                    .detail("boundary already handled (state.json)").build())
                    .getResponse().getStatus()).isEqualTo(201);

            assertThat(resourceActionResultRepository.count()).isEqualTo(2);
            mockMvc.perform(get("/api/v1/resources/" + key + "/action-results"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].status").value("skipped_duplicate"))
                    .andExpect(jsonPath("$[1].status").value("ok"));
        }

        @Test
        void acceptingAReportDoesNotTouchTheDeclaration() throws Exception {
            // The sentence "wiki records the report and acts on nothing" has to be an
            // assertion somewhere. A report naming `command` against a resource that
            // declared `wol` is stored as reported and changes no declaration: the log is
            // the adapter's account, the declaration is the operator's wish.
            String key = createResource("ar-noop");
            mockMvc.perform(put("/api/v1/resources/" + key + "/actions")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ResourceActionsRequestDTO.builder()
                                            .onStart(ResourceActionRequestDTO.builder()
                                                    .kind("wol")
                                                    .payload(Map.of("mac", "AA:BB:CC:DD:EE:FF"))
                                                    .build())
                                            .build())))
                    .andExpect(status().isOk());

            postResult(key, report().build());

            mockMvc.perform(get("/api/v1/resources/" + key + "/actions"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.onStart.kind").value("wol"));
            assertThat(resourceActionRepository.count()).isEqualTo(1);
        }
    }

    // ── the read ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("GET /resources/{key}/action-results")
    class Read {

        @Test
        void theRoundTripReturnsWhatWasReported() throws Exception {
            String key = createResource("ar-round");
            postResult(key, report().build());

            MvcResult read = getResults(key, null);
            assertThat(read.getResponse().getStatus()).isEqualTo(200);
            assertThat(body(read))
                    .contains("\"action\":\"on_stop\"")
                    .contains("\"kind\":\"command\"")
                    .contains("\"status\":\"ok\"")
                    .contains("\"adapter\":\"herne-207\"")
                    .contains("\"atUtc\":\"2026-11-23T20:30:00Z\"");
        }

        @Test
        void anEmptyLogIsAnEmptyListNotA404() throws Exception {
            // "nothing has ever been reported" is the normal state of a resource whose
            // adapter is not installed yet, and an empty list says that without the caller
            // having to guess whether the resource exists.
            String key = createResource("ar-empty");
            MvcResult read = getResults(key, null);

            assertThat(read.getResponse().getStatus()).isEqualTo(200);
            assertThat(body(read)).isEqualTo("[]");
        }

        @Test
        void theNewestReportComesFirst() throws Exception {
            // The read is "what happened last", and the only ordering the endpoint
            // promises is by receipt. Asserting the positions rather than the presence of
            // both strings is what makes this a test about order.
            String key = createResource("ar-order");
            postResult(key, report().detail("first").build());
            postResult(key, report().status("skipped_duplicate").detail("second").build());

            mockMvc.perform(get("/api/v1/resources/" + key + "/action-results"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].detail").value("second"))
                    .andExpect(jsonPath("$[1].detail").value("first"));
        }

        @Test
        void limitCapsTheRowsBecauseThisTableGrowsEveryBoundary() throws Exception {
            String key = createResource("ar-limit");
            for (int i = 0; i < 3; i++) {
                postResult(key, report().detail("report-" + i).build());
            }

            assertThat(body(getResults(key, "limit=2"))).contains("report-2").contains("report-1")
                    .doesNotContain("report-0");
        }

        @Test
        void aLimitOutsideTheRangeIsRefused() throws Exception {
            String key = createResource("ar-limit-range");
            for (String bad : List.of("0", "101", "-3")) {
                MvcResult refused = getResults(key, "limit=" + bad);
                assertThat(refused.getResponse().getStatus())
                        .as("limit=%s", bad)
                        .isEqualTo(400);
                assertThat(body(refused)).contains("100");
            }
        }

        @Test
        void aLimitThatIsNotANumberIsRefusedRatherThanIgnored() throws Exception {
            // "všetko" is what a caller means by leaving the parameter out; answering it
            // with 100 rows would be a different question than the one asked.
            String key = createResource("ar-limit-word");
            MvcResult refused = getResults(key, "limit=vsetko");

            assertThat(refused.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(refused)).contains("limit");
        }

        @Test
        void anUnknownResourceKeyIs404() throws Exception {
            assertThat(getResults("ar-nope-read", null).getResponse().getStatus())
                    .isEqualTo(404);
        }

        @Test
        void theLogOfOneResourceDoesNotLeakTheLogOfAnother() throws Exception {
            String first = createResource("ar-mine");
            String second = createResource("ar-theirs");
            postResult(first, report().detail("mine").build());
            postResult(second, report().detail("theirs").build());

            assertThat(body(getResults(first, null))).contains("mine").doesNotContain("theirs");
        }
    }
}
