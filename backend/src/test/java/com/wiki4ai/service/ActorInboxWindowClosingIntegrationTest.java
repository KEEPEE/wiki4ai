package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ActorAvailabilityRequestDTO;
import com.wiki4ai.dto.InboxItemDTO;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.ProjectDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorAvailabilityRepository;
import com.wiki4ai.repository.ActorOverrideRepository;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.ReservationRepository;
import com.wiki4ai.repository.ResourceAvailabilityRepository;
import com.wiki4ai.repository.ResourceOverrideRepository;
import com.wiki4ai.repository.ResourceRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemRepository;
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
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-251 MR2: the {@code window_closing} inbox stream.
 *
 * <h2>The stream that has no table</h2>
 * Every other inbox stream is a projection of rows. This one is a computation: it asks the
 * same {@link WindowClosingService} that decides the claim gate whether the actor's window
 * closes inside the threshold, and reports the answer. Nothing is written for it, so
 * several assertions here are about the <b>absence</b> of rows — the entry is present while
 * the tables behind every other stream are empty, and it is gone as soon as the clock says
 * the window is no longer closing. A stored warning would need a sweeper, would go stale,
 * and would be a second copy of a fact the schedule already determines.
 *
 * <h2>The one assertion this class exists for</h2>
 * The warning and the refusal come from the same computation and the same threshold. If
 * they were two implementations, the warning could arrive after the door had shut — which
 * is the entire failure mode this stream is meant to prevent — and no single test of either
 * half would notice. {@link #warningAndRefusalComeFromTheSameComputation} puts both under
 * one fixture and asserts they agree.
 *
 * <h2>Derive-at-read needs a cursor more than the others do</h2>
 * A row-based stream announces a fact once because the row is consumed by the position.
 * A derived stream recomputes the same fact on every poll, so the cursor is the only thing
 * that stops an agent from being told about the same closing window every minute until it
 * shuts. The entry's {@code id} is the epoch second of the boundary for exactly that
 * reason: it is monotone, it is stable across polls, and two different closings never
 * collide.
 *
 * <p>MockMvc runs with {@code addFilters = false}; the authentication is the one this
 * class installs. Not {@code @DirtiesContext} (SPEC rule 5b): isolation is by rows, in
 * {@code cleanState()}, before and after every test.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-251 MR2: inbox stream window_closing, derived at read")
class ActorInboxWindowClosingIntegrationTest {

    private static final String OWNER = "win251_owner";
    private static final String PROJECT = "win251-project";

    private static final ZoneId BRATISLAVA = ZoneId.of("Europe/Bratislava");

    /** Monday 2026-11-23, 10:00 in Europe/Bratislava (09:00 UTC). */
    private static final Instant FIXED_NOW = Instant.parse("2026-11-23T09:00:00Z");

    @MockBean
    private Clock clock;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectActorRepository projectActorRepository;

    @Autowired
    private ProjectPermissionRepository projectPermissionRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private ResourceRepository resourceRepository;

    @Autowired
    private ResourceAvailabilityRepository resourceAvailabilityRepository;

    @Autowired
    private ResourceOverrideRepository resourceOverrideRepository;

    @Autowired
    private ActorAvailabilityRepository actorAvailabilityRepository;

    @Autowired
    private ActorOverrideRepository actorOverrideRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ProjectService projectService;

    private Long agentActorId;
    private Long projectId;

    // ── fixtures ──────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() {
        given(clock.instant()).willReturn(FIXED_NOW);
        given(clock.getZone()).willReturn(BRATISLAVA);
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        agentActorId = saveActor("win251-agent", OWNER).getId();
        projectId = createProject("Win251 Project", PROJECT, OWNER);
        authenticate(OWNER, agentActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children before parents; the availability tables are written by this class. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM reservations");
        jdbcTemplate.execute("DELETE FROM resource_actions");
        jdbcTemplate.execute("DELETE FROM resource_overrides");
        jdbcTemplate.execute("DELETE FROM resource_availability");
        jdbcTemplate.execute("DELETE FROM resources");
        jdbcTemplate.execute("DELETE FROM actor_overrides");
        jdbcTemplate.execute("DELETE FROM actor_availability");
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);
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

    private Long createProject(String name, String slug, String username) {
        ProjectDTO project = projectService.createProject(
                ProjectCreateDTO.builder().name(name)
                        .visibility(Project.VISIBILITY_PUBLIC).build(), username);
        assertThat(project.getSlug()).isEqualTo(slug);
        return project.getId();
    }

    private void authenticate(String username, Long actorId) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L, userIdOf(username),
                actorId, List.of("read", "write")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    /**
     * A window open at the pinned instant and closing at {@code closeUtc} (UTC), so the
     * distance from the pinned now to the boundary is exactly what the test says it is.
     */
    private void actorWindowClosingAt(String closeUtc) throws Exception {
        mockMvc.perform(put("/api/v1/actors/" + agentActorId + "/availability")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                ActorAvailabilityRequestDTO.builder()
                                        .days("Mon-Sun").from("00:00").to(closeUtc)
                                        .tz("UTC").build())))
                .andExpect(status().isOk());
    }

    private JsonNode readInbox(String cursor) throws Exception {
        String query = cursor == null ? "" : "?cursor=" + urlEncode(cursor);
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox" + query))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private List<JsonNode> streamOf(JsonNode inbox, String stream) {
        List<JsonNode> hits = new java.util.ArrayList<>();
        for (JsonNode item : inbox.get("items")) {
            if (stream.equals(item.get("stream").asText())) {
                hits.add(item);
            }
        }
        return hits;
    }

    private Map<String, Long> positionsOf(String cursor) {
        String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        Map<String, Long> positions = new HashMap<>();
        for (String part : decoded.split(",")) {
            String[] pair = part.split(":");
            positions.put(pair[0], Long.parseLong(pair[1]));
        }
        return positions;
    }

    private Long readyItem(String title) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", projectId);
        body.put("title", title);
        body.put("status", "ready");
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        return objectMapper.readTree(result.getResponse().getContentAsString(
                StandardCharsets.UTF_8)).get("id").asLong();
    }

    private MvcResult claim(Long itemId) throws Exception {
        return mockMvc.perform(post("/api/v1/work-items/" + itemId + "/claim")).andReturn();
    }

    // ── the stream ────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("the warning is there when the window is closing")
    class Warning {

        @Test
        void aWindowClosingInTenMinutesIsAnnouncedWithEverythingTheAgentNeeds()
                throws Exception {
            actorWindowClosingAt("09:10");

            JsonNode entry = streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING)
                    .get(0);

            assertThat(entry.get("stream").asText()).isEqualTo("window_closing");
            assertThat(entry.get("kind").asText()).isEqualTo("window_closing");
            assertThat(entry.get("body").asText())
                    .contains("win251-agent")
                    .contains("2026-11-23T09:10:00Z")
                    .contains("10 minute(s) left");
            JsonNode payload = entry.get("payload");
            assertThat(payload.get("subject").asText()).isEqualTo("actor");
            assertThat(payload.get("subjectId").asLong()).isEqualTo(agentActorId);
            assertThat(payload.get("handle").asText()).isEqualTo("win251-agent");
            assertThat(payload.get("closesAtUtc").asText()).isEqualTo("2026-11-23T09:10:00Z");
            assertThat(payload.get("minutesLeft").asLong()).isEqualTo(10);
            assertThat(payload.get("thresholdMinutes").asLong()).isEqualTo(15);
            assertThat(payload.get("consequence").asText()).contains("WINDOW_CLOSING");
            // createdAt is the boundary, not the moment of the read: the entry is about one
            // instant, and a reader sorting by createdAt sorts by the fact.
            // startsWith, not isEqualTo: a LocalDateTime of a whole minute serializes as
            // "2026-11-23T09:10" (ISO drops the zero seconds), and this assertion is about
            // which instant the entry is dated at, not about the formatter.
            assertThat(entry.get("createdAt").asText()).startsWith("2026-11-23T09:10");
        }

        @Test
        void theIdIsTheEpochSecondOfTheBoundarySoTwoPollsCannotDisagreeAboutIdentity()
                throws Exception {
            actorWindowClosingAt("09:10");
            long boundary = Instant.parse("2026-11-23T09:10:00Z").getEpochSecond();

            JsonNode first = streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING).get(0);
            JsonNode again = streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING).get(0);

            assertThat(first.get("id").asLong()).isEqualTo(boundary);
            assertThat(again.get("id").asLong())
                    .as("the same closing has one id, computed, not assigned — that is what "
                            + "makes the entry self-deduplicating")
                    .isEqualTo(first.get("id").asLong());
        }

        @Test
        void exactlyFifteenMinutesWarnsBecauseTheThresholdIsInclusive() throws Exception {
            // The same edge as the claim gate, on purpose: the warning has to be on the
            // screen at the minute the refusal starts, or it is a warning that arrives late.
            actorWindowClosingAt("09:15");
            assertThat(streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING)).hasSize(1);
        }

        @Test
        void thirtyMinutesAwayIsSilence() throws Exception {
            actorWindowClosingAt("09:30");
            assertThat(streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING)).isEmpty();
        }

        @Test
        void anActorWithNoScheduleIsSilent() throws Exception {
            assertThat(streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING)).isEmpty();
        }
    }

    @Nested
    @DisplayName("derived, not stored")
    class DerivedAtRead {

        @Test
        void theWarningExistsWhileEveryTableBehindTheOtherStreamsIsEmpty() throws Exception {
            actorWindowClosingAt("09:10");

            JsonNode inbox = readInbox(null);
            assertThat(streamOf(inbox, InboxItemDTO.STREAM_WINDOW_CLOSING)).hasSize(1);

            assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM work_items", Long.class))
                    .isZero();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM work_item_comments", Long.class)).isZero();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM work_item_events", Long.class)).isZero();
        }

        @Test
        void theWarningFollowsTheClockAndNotAStoredRow() throws Exception {
            // The whole point of deriving at read: move the instant and the answer moves
            // with it, with nothing to sweep. At 09:20 the window closed ten minutes ago,
            // so there is nothing closing to warn about.
            actorWindowClosingAt("09:10");
            assertThat(streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING)).hasSize(1);

            given(clock.instant()).willReturn(Instant.parse("2026-11-23T09:20:00Z"));
            assertThat(streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING))
                    .as("no row was ever written, so nothing is left behind to expire")
                    .isEmpty();
        }

        @Test
        void anOverrideThatShutsTheWindowSoonWarnsToo() throws Exception {
            // The warning reads the effective schedule, the same one the schedule endpoint
            // publishes: an operator's override moves the door and moves the warning.
            actorWindowClosingAt("12:00");
            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/override")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("from", "2026-11-23T09:05:00Z",
                                            "to", "2026-11-23T11:00:00Z",
                                            "mode", "off", "note", "porucha"))))
                    .andExpect(status().isCreated());

            JsonNode entry = streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING).get(0);
            assertThat(entry.get("payload").get("closesAtUtc").asText())
                    .isEqualTo("2026-11-23T09:05:00Z");
        }
    }

    @Nested
    @DisplayName("the warning and the refusal are one computation")
    class SameComputationAsTheGate {

        @Test
        void warningAndRefusalComeFromTheSameComputation() throws Exception {
            actorWindowClosingAt("09:10");

            JsonNode entry = streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING).get(0);
            MvcResult refusal = claim(readyItem("gated item"));

            assertThat(refusal.getResponse().getStatus()).isEqualTo(409);
            String message = refusal.getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(message).contains("WINDOW_CLOSING");

            // Not two thresholds that happen to agree today: the same boundary instant and
            // the same threshold appear in both answers.
            assertThat(entry.get("payload").get("closesAtUtc").asText())
                    .isEqualTo("2026-11-23T09:10:00Z");
            assertThat(message).contains("2026-11-23T09:10:00Z");
            assertThat(entry.get("payload").get("thresholdMinutes").asLong())
                    .isEqualTo(15);
            assertThat(message).contains("15 minute threshold");
        }

        @Test
        void whenThereIsNoWarningTheClaimIsAllowed() throws Exception {
            actorWindowClosingAt("09:30");
            assertThat(streamOf(readInbox(null), InboxItemDTO.STREAM_WINDOW_CLOSING)).isEmpty();
            assertThat(claim(readyItem("ungated item")).getResponse().getStatus()).isEqualTo(200);
        }
    }

    @Nested
    @DisplayName("the cursor does what a derived stream needs it to do")
    class Cursor {

        @Test
        void theSameClosingIsNotAnnouncedTwiceToTheSameReader() throws Exception {
            actorWindowClosingAt("09:10");

            JsonNode first = readInbox(null);
            assertThat(streamOf(first, InboxItemDTO.STREAM_WINDOW_CLOSING)).hasSize(1);

            JsonNode second = readInbox(first.get("nextCursor").asText());
            assertThat(streamOf(second, InboxItemDTO.STREAM_WINDOW_CLOSING))
                    .as("the entry recomputes itself on every read, so the cursor is the "
                            + "only thing that stops the same warning arriving every poll")
                    .isEmpty();
        }

        @Test
        void theCursorCarriesTheSeventhPositionAndItIsTheBoundary() throws Exception {
            actorWindowClosingAt("09:10");

            Map<String, Long> positions =
                    positionsOf(readInbox(null).get("nextCursor").asText());

            assertThat(positions).containsKeys(InboxItemDTO.STREAM_WINDOW_CLOSING);
            assertThat(positions.get(InboxItemDTO.STREAM_WINDOW_CLOSING))
                    .isEqualTo(Instant.parse("2026-11-23T09:10:00Z").getEpochSecond());
        }

        @Test
        void aCursorWrittenBeforeTheSeventhStreamExistedIsStillAccepted() throws Exception {
            // An agent mid-pagination holds a six-position cursor from the previous
            // deployment. A 400 on upgrade would break every running agent at the moment
            // this shipped, and would look like the agent's mistake.
            actorWindowClosingAt("09:10");
            String legacy = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ("item:0,comment:0,mention:0,released:0,events:0,escalation:0")
                            .getBytes(StandardCharsets.UTF_8));

            JsonNode page = readInbox(legacy);

            assertThat(streamOf(page, InboxItemDTO.STREAM_WINDOW_CLOSING))
                    .as("the missing position means 0, which re-reads that stream from its "
                            + "start — late is acceptable, lost is not")
                    .hasSize(1);
            assertThat(positionsOf(page.get("nextCursor").asText()))
                    .containsKey(InboxItemDTO.STREAM_WINDOW_CLOSING);
        }

        @Test
        void aFourPositionCursorFromTheOldestDeploymentIsStillAccepted() throws Exception {
            actorWindowClosingAt("09:10");
            String oldest = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    "item:0,comment:0,mention:0,released:0".getBytes(StandardCharsets.UTF_8));

            assertThat(streamOf(readInbox(oldest), InboxItemDTO.STREAM_WINDOW_CLOSING))
                    .hasSize(1);
        }

        @Test
        void aLaterClosingIsAnnouncedEvenAfterAnEarlierOneWasAlreadyRead() throws Exception {
            // The cursor advances to the boundary that was announced; the next boundary is
            // a larger epoch second, so it is a new fact and is announced. This is why the
            // id is the boundary and not a row id: two closings are two facts.
            actorWindowClosingAt("09:10");
            String afterFirst = readInbox(null).get("nextCursor").asText();
            assertThat(streamOf(readInbox(afterFirst), InboxItemDTO.STREAM_WINDOW_CLOSING))
                    .isEmpty();

            // Move the close out and back in: the window now closes at 09:12 instead.
            actorWindowClosingAt("09:12");
            List<JsonNode> next = streamOf(readInbox(afterFirst),
                    InboxItemDTO.STREAM_WINDOW_CLOSING);
            assertThat(next).hasSize(1);
            assertThat(next.get(0).get("payload").get("closesAtUtc").asText())
                    .isEqualTo("2026-11-23T09:12:00Z");
        }
    }
}
