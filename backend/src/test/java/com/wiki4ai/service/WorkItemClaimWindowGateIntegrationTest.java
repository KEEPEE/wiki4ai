package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ActorAvailabilityRequestDTO;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.ProjectDTO;
import com.wiki4ai.dto.ResourceAvailabilityRequestDTO;
import com.wiki4ai.dto.ResourceRequestDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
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
 * WIKI4AI-251 MR2: the planning gate on the claim.
 *
 * <h2>What is being pinned</h2>
 * A claim is a promise about the next 45 minutes (the lease). The gate refuses that
 * promise when the window it would be kept in is about to shut: 409 with the machine
 * readable token {@code WINDOW_CLOSING}, and the item left exactly as it was — still
 * {@code ready}, no assignee, no claim token, no lease. The refusal is asserted at the
 * row level too, because "the gate did not half-claim it" is not something a status
 * code can show.
 *
 * <h2>The threshold, and where its edge sits</h2>
 * {@code wiki4ai.availability.window-closing-minutes} is 15. The comparison is
 * <b>inclusive</b>: a window with exactly 15 minutes left is refused. That is a decision
 * and it is pinned at the second, because the two readings differ only at that one
 * instant and a test that avoids the edge would let either reading ship. Inclusive is
 * the reading that matches the purpose — a 45-minute lease does not fit in 15 minutes
 * either way — and it is the same comparison the inbox warning uses, so the warning and
 * the refusal cannot disagree at the minute they meet.
 *
 * <h2>What must NOT fire</h2>
 * The gate fires on a window that is <i>closing</i>, not on one that is <i>not open</i>.
 * An actor with no schedule works around the clock and is never gated. An actor whose
 * window is shut but does not close again for a day is not closing. Those two cases are
 * the difference between a gate and a lockout, and each has its own test.
 *
 * <p>MockMvc runs with {@code addFilters = false}; the authentication is the one this
 * class installs. Not {@code @DirtiesContext} (SPEC rule 5b): isolation is by rows, in
 * {@code cleanState()}, before and after every test.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-251 MR2: claim refused with WINDOW_CLOSING")
class WorkItemClaimWindowGateIntegrationTest {

    private static final String OWNER = "gate251_owner";
    private static final String PROJECT = "gate251-project";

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

    // Field names matter: SharedTableStateScanner maps a repository field name to a table
    // name, which is what makes the DELETEs in cleanState() count as the clears that
    // justify asserting table totals.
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
        // ADMIN because these fixtures create resources, and POST /api/v1/resources is
        // admin-only. Since WIKI4AI-141 the ADMIN role rides only a human session, so
        // the token below carries the resource family's own rung, 'admin:resources'.
        // The gate itself is not about roles: the claim path is the same for
        // an ordinary user, and the resource ACL is pinned in ResourceService tests.
        saveUser(OWNER, Role.ADMIN);
        agentActorId = saveActor("gate251-agent", OWNER).getId();
        projectId = createProject("Gate251 Project", PROJECT, OWNER);
        authenticate(OWNER, agentActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /**
     * Children before parents. The availability and override tables are cleared here
     * because this class writes them (rule 5b), and reservations before resources
     * because a reservation references one.
     */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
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
                actorId, List.of("read", "write", "admin:resources")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    /** Create a work item that is ready to be claimed; returns its id. */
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

    /**
     * Give the acting actor a recurring window that is open at the pinned instant and
     * closes at {@code closeUtc}, in UTC. Written in UTC because every offset below is
     * stated relative to the pinned UTC instant.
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

    /** A resource with no availability row at all — the "no schedule" half of the gate. */
    private String resourceWithoutSchedule(String key) throws Exception {
        mockMvc.perform(post("/api/v1/resources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(ResourceRequestDTO.builder()
                                .key(key).name("Resource " + key).capacity(4).build())))
                .andExpect(status().isCreated());
        return key;
    }

    /** The same shape for a resource, so the two halves of the gate read alike. */
    private String resourceWindowClosingAt(String key, String closeUtc) throws Exception {
        resourceWithoutSchedule(key);
        mockMvc.perform(put("/api/v1/resources/" + key + "/availability")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                ResourceAvailabilityRequestDTO.builder()
                                        .days("Mon-Sun").from("00:00").to(closeUtc)
                                        .tz("UTC").build())))
                .andExpect(status().isOk());
        return key;
    }

    /** Bind an item to a resource the way the ledger does: an unreleased reservation. */
    private void reserve(String key, Long itemId) throws Exception {
        mockMvc.perform(post("/api/v1/resources/" + key + "/reserve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("slots", "1", "workItemId", itemId,
                                        "reason", "gate fixture"))))
                .andExpect(status().isCreated());
    }

    private WorkItem reload(Long id) {
        return workItemRepository.findById(id).orElseThrow();
    }

    private String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    // ── the actor's own window ────────────────────────────────────────────────

    @Nested
    @DisplayName("the actor's window is closing")
    class ActorWindow {

        @Test
        void tenMinutesLeftRefusesTheClaimAndSaysSo() throws Exception {
            actorWindowClosingAt("09:10");
            Long item = readyItem("ten minutes left");

            MvcResult result = claim(item);
            assertThat(result.getResponse().getStatus()).isEqualTo(409);
            assertThat(body(result)).contains("WINDOW_CLOSING")
                    .as("the message names the instant and the threshold, so the caller "
                            + "can tell this 409 from 'somebody else claimed it'")
                    .contains("2026-11-23T09:10:00Z")
                    .contains("15");
        }

        @Test
        void aRefusedClaimLeavesTheItemClaimableBySomeoneWhoseWindowIsOpen() throws Exception {
            actorWindowClosingAt("09:10");
            Long item = readyItem("untouched");

            claim(item).getResponse();

            WorkItem after = reload(item);
            assertThat(after.getStatus()).isEqualTo(WorkItem.STATUS_READY);
            assertThat(after.getAssigneeActorId()).isNull();
            assertThat(after.getClaimToken()).isNull();
            assertThat(after.getLeaseExpiresAt()).isNull();
        }

        @Test
        void thirtyMinutesLeftIsClaimedNormally() throws Exception {
            actorWindowClosingAt("09:30");
            Long item = readyItem("thirty minutes left");

            assertThat(claim(item).getResponse().getStatus()).isEqualTo(200);
            assertThat(reload(item).getStatus()).isEqualTo(WorkItem.STATUS_CLAIMED);
        }

        @Test
        void exactlyFifteenMinutesLeftIsRefusedBecauseTheEdgeIsInclusive() throws Exception {
            // The pinned decision, at the second: 15 minutes is inside the threshold.
            // A 45-minute lease does not fit in 15 minutes, and the inbox warning uses the
            // same comparison, so the two agree at the minute they meet.
            actorWindowClosingAt("09:15");
            Long item = readyItem("exactly fifteen");

            MvcResult result = claim(item);
            assertThat(result.getResponse().getStatus()).isEqualTo(409);
            assertThat(body(result)).contains("WINDOW_CLOSING");
        }

        @Test
        void oneSecondPastFifteenMinutesIsAllowed() throws Exception {
            // The other side of the same edge. Without this pair the threshold could be
            // inclusive or exclusive and the suite would not know which it shipped.
            actorWindowClosingAt("09:15:01");
            Long item = readyItem("fifteen minutes and a second");

            assertThat(claim(item).getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        void anActorWithNoScheduleIsNeverGatedBecauseItWorksAroundTheClock() throws Exception {
            // The most important negative in this class. No availability row is not "closed
            // soon"; it is "no window was ever declared", and gating on that would lock out
            // every agent that has not been configured yet.
            Long item = readyItem("no schedule at all");

            assertThat(claim(item).getResponse().getStatus()).isEqualTo(200);
            assertThat(actorAvailabilityRepository.count()).isZero();
        }

        @Test
        void aWindowThatIsShutButNotClosingAgainSoonIsNotGated() throws Exception {
            // The difference between a gate and a lockout. The window belongs to Tuesday, so
            // at Monday 09:00 the actor is closed — and the next close is more than a day
            // away. "Not open" is not "closing".
            mockMvc.perform(put("/api/v1/actors/" + agentActorId + "/availability")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ActorAvailabilityRequestDTO.builder()
                                            .days("Tue").from("09:00").to("17:00")
                                            .tz("UTC").build())))
                    .andExpect(status().isOk());
            Long item = readyItem("closed now, closes again tomorrow");

            assertThat(claim(item).getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        void aWindowThatOpensAndShutsInsideTheThresholdIsGated() throws Exception {
            // Closed at the pinned instant, opening at 09:05 and shutting at 09:10: the next
            // close is 10 minutes away, and a lease taken now would outlive the window
            // before it ever got to run. The gate asks when the window next closes, not
            // whether it is open right now.
            mockMvc.perform(put("/api/v1/actors/" + agentActorId + "/availability")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    ActorAvailabilityRequestDTO.builder()
                                            .days("Mon-Sun").from("09:05").to("09:10")
                                            .tz("UTC").build())))
                    .andExpect(status().isOk());
            Long item = readyItem("opens and shuts inside the net");

            MvcResult result = claim(item);
            assertThat(result.getResponse().getStatus()).isEqualTo(409);
            assertThat(body(result)).contains("WINDOW_CLOSING");
        }

        @Test
        void anOffOverrideThatShutsTheWindowSoonIsGated() throws Exception {
            // The recurring window closes at 12:00, well outside the threshold; an 'off'
            // override that starts at 09:05 closes the EFFECTIVE window at 09:05. The gate
            // reads the same effective schedule the schedule endpoint publishes, so an
            // operator's override moves the door.
            actorWindowClosingAt("12:00");
            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/override")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("from", "2026-11-23T09:05:00Z",
                                            "to", "2026-11-23T11:00:00Z",
                                            "mode", "off", "note", "porucha"))))
                    .andExpect(status().isCreated());
            Long item = readyItem("override shuts it in five minutes");

            MvcResult result = claim(item);
            assertThat(result.getResponse().getStatus()).isEqualTo(409);
            assertThat(body(result)).contains("WINDOW_CLOSING")
                    .contains("2026-11-23T09:05:00Z");
        }
    }

    // ── the window of a resource the item is bound to ─────────────────────────

    @Nested
    @DisplayName("the window of a resource the item is bound to is closing")
    class ResourceWindow {

        @Test
        void anItemReservedOnAResourceThatShutsSoonIsRefused() throws Exception {
            // The actor has no schedule at all, so this 409 can only come from the
            // resource half of the gate.
            String key = resourceWindowClosingAt("gate251-box", "09:10");
            Long item = readyItem("bound to a shutting box");
            reserve(key, item);

            MvcResult result = claim(item);
            assertThat(result.getResponse().getStatus()).isEqualTo(409);
            assertThat(body(result)).contains("WINDOW_CLOSING").contains("gate251-box");
        }

        @Test
        void anItemBoundToNothingIsJudgedOnItsActorAlone() throws Exception {
            // No reservation means no resource window to consider. The actor is open until
            // 09:30, so the claim goes through.
            actorWindowClosingAt("09:30");
            Long item = readyItem("bound to nothing");

            assertThat(claim(item).getResponse().getStatus()).isEqualTo(200);
            assertThat(reservationRepository.count()).isZero();
        }

        @Test
        void aResourceWithNoScheduleContributesNoDeadline() throws Exception {
            String key = resourceWithoutSchedule("gate251-unscheduled");
            Long item = readyItem("resource without a schedule");
            reserve(key, item);

            assertThat(claim(item).getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        void aReleasedReservationStopsBindingTheItemToThatResource() throws Exception {
            // The ledger is the binding, so the ledger's state is the answer: a released
            // reservation no longer says "this item needs that box".
            String key = resourceWindowClosingAt("gate251-released", "09:10");
            Long item = readyItem("reservation already released");
            reserve(key, item);
            Long reservationId = reservationRepository
                    .findByWorkItemIdAndReleasedAtIsNull(item).get(0).getId();
            jdbcTemplate.update("UPDATE reservations SET released_at = ? WHERE id = ?",
                    java.sql.Timestamp.from(FIXED_NOW), reservationId);

            assertThat(claim(item).getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        void theEarliestOfSeveralClosingWindowsIsTheOneNamed() throws Exception {
            String later = resourceWindowClosingAt("gate251-later", "09:14");
            String sooner = resourceWindowClosingAt("gate251-sooner", "09:06");
            Long item = readyItem("two boxes, two deadlines");
            reserve(later, item);
            reserve(sooner, item);

            MvcResult result = claim(item);
            assertThat(result.getResponse().getStatus()).isEqualTo(409);
            assertThat(body(result)).contains("gate251-sooner")
                    .contains("2026-11-23T09:06:00Z");
        }
    }

    // ── the gate is a gate, not a different claim ─────────────────────────────

    @Nested
    @DisplayName("the gate does not disturb the claim it refuses")
    class DoesNotDisturb {

        @Test
        void aSecondClaimOfAGatedItemIsRefusedTheSameWayAndNotAsAlreadyClaimed()
                throws Exception {
            actorWindowClosingAt("09:10");
            Long item = readyItem("refused twice");

            assertThat(claim(item).getResponse().getStatus()).isEqualTo(409);
            MvcResult second = claim(item);
            assertThat(second.getResponse().getStatus()).isEqualTo(409);
            assertThat(body(second)).contains("WINDOW_CLOSING")
                    .as("the item is still ready, so the second refusal is the same "
                            + "refusal and not the 409 of a taken item");
        }

        @Test
        void theGateRunsBeforeTheClaimSoNoLeaseIsWrittenOnTheWayOut() throws Exception {
            // Order matters and is asserted: the gate sits between the dependency gate and
            // the atomic UPDATE. If it ran after, a refused claim would still have taken
            // the item for 45 minutes.
            actorWindowClosingAt("09:10");
            Long item = readyItem("no lease written");

            claim(item).getResponse();

            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM work_items WHERE id = ? AND status = 'ready'",
                    Long.class, item)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM work_items WHERE id = ? AND claim_token IS NULL",
                    Long.class, item)).isEqualTo(1);
        }
    }

    // ── queue/next: the same fact, said before the refusal ────────────────────

    @Nested
    @DisplayName("queue/next warns with the fact the claim refuses with")
    class QueueNextWarns {

        /**
         * The endpoint is {@code GET /api/v1/projects/{projectId}/actors/me/next} —
         * WIKI4AI-244's "čo ďalej". There is no literal {@code /queue/next} path in
         * this API; the MCP tool {@code queue_next} and the CLI command {@code next}
         * both call this one. It is the call that decides to claim, which is why the
         * window gate has a second mouth here.
         */
        private void joinProject() {
            ProjectActor assignment = new ProjectActor();
            assignment.setProjectId(projectId);
            assignment.setActorId(agentActorId);
            assignment.setRole("worker");
            projectActorRepository.save(assignment);
        }

        private void queueOf(Long... itemIds) throws Exception {
            mockMvc.perform(post("/api/v1/projects/" + projectId + "/actors/" + agentActorId
                            + "/queue")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("itemIds", List.of(itemIds)))))
                    .andExpect(status().isOk());
        }

        private JsonNode next() throws Exception {
            MvcResult result = mockMvc.perform(
                    get("/api/v1/projects/" + projectId + "/actors/me/next")).andReturn();
            assertThat(result.getResponse().getStatus())
                    .as("a queue whose window is closing is still a full queue — the answer "
                            + "stays 200, it does not become the 'nothing claimable' 204")
                    .isEqualTo(200);
            return objectMapper.readTree(result.getResponse().getContentAsString(
                    StandardCharsets.UTF_8));
        }

        @Test
        void theWarningNamesTheActorWindowAndTheClaimRefusesOnTheSameInstant()
                throws Exception {
            joinProject();
            Long item = readyItem("queued behind a closing window");
            queueOf(item);
            actorWindowClosingAt("09:10");

            JsonNode warning = next().get("windowClosing");

            assertThat(warning.get("subject").asText()).isEqualTo("actor");
            assertThat(warning.get("subjectId").asLong()).isEqualTo(agentActorId);
            assertThat(warning.get("name").asText()).isEqualTo("gate251-agent");
            assertThat(warning.get("closesAtUtc").asText()).isEqualTo("2026-11-23T09:10:00Z");
            assertThat(warning.get("minutesLeft").asLong()).isEqualTo(10);
            assertThat(warning.get("thresholdMinutes").asLong()).isEqualTo(15);
            assertThat(warning.get("consequence").asText()).contains("WINDOW_CLOSING");

            // One fact, two mouths, one number: the instant the queue named is the
            // instant the refusal names.
            MvcResult refusal = claim(item);
            assertThat(refusal.getResponse().getStatus()).isEqualTo(409);
            assertThat(refusal.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .contains("WINDOW_CLOSING")
                    .contains("2026-11-23T09:10:00Z");
        }

        @Test
        void anItemBoundToAClosingResourceIsNamedWithItsReservation() throws Exception {
            // No actor schedule at all: the only closing window is the box the item is
            // holding, and the warning has to name the reservation, because that is what
            // the caller can act on (extend the resource, or release the hold).
            joinProject();
            Long item = readyItem("queued on a closing box");
            queueOf(item);
            String key = resourceWindowClosingAt("gate251-box", "09:06");
            reserve(key, item);

            JsonNode warning = next().get("windowClosing");

            assertThat(warning.get("subject").asText()).isEqualTo("resource");
            assertThat(warning.get("name").asText()).isEqualTo(key);
            assertThat(warning.get("closesAtUtc").asText()).isEqualTo("2026-11-23T09:06:00Z");
            assertThat(warning.get("reservationId").asLong()).isPositive();
            assertThat(claim(item).getResponse().getStatus()).isEqualTo(409);
        }

        @Test
        void nothingIsWarnedWhenNothingIsClosing() throws Exception {
            joinProject();
            Long item = readyItem("queued with no schedule");
            queueOf(item);

            JsonNode warning = next().get("windowClosing");
            assertThat(warning == null || warning.isNull())
                    .as("an actor with no availability row works around the clock, and the "
                            + "field is null rather than an empty object. (A JSON null is a "
                            + "NullNode, not a Java null — the check is on the node's "
                            + "isNull(), which is why this is written out.)")
                    .isTrue();
            assertThat(claim(item).getResponse().getStatus()).isEqualTo(200);
        }

        @Test
        void theWarningDoesNotPretendTheQueueIsEmpty() throws Exception {
            // The 204 path fires a 'fronta prázdna' handoff to the director. Firing it
            // because a window is closing would tell the director to reap work nobody
            // asked to reap — so the queue must stay a queue.
            joinProject();
            Long item = readyItem("queued, window closing, still a queue");
            queueOf(item);
            actorWindowClosingAt("09:10");

            JsonNode answer = next();
            assertThat(answer.get("item").get("id").asLong()).isEqualTo(item);
            assertThat(answer.get("queueSize").asInt()).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM work_item_comments", Long.class))
                    .as("no 'fronta prázdna' event was written")
                    .isZero();
        }
    }
}
