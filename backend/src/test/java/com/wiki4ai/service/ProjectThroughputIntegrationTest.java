package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ActorAvailability;
import com.wiki4ai.model.ActorOverride;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Resource;
import com.wiki4ai.model.ResourceAvailability;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorAvailabilityRepository;
import com.wiki4ai.repository.ActorOverrideRepository;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.ResourceAvailabilityRepository;
import com.wiki4ai.repository.ResourceRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The per-actor throughput of WIKI4AI-247, corrected by WIKI4AI-262: closed items,
 * merged MRs (observed in the window, holder and author views), median work time from
 * the first activity with reliable/unreliable sample flags, and idle/offline seconds
 * against the effective availability window — all over a window, derived from
 * {@code work_item_events}, {@code work_item_comments}, {@code work_item_changes} and
 * the availability rows of WIKI4AI-251, with no stored state.
 *
 * <h2>Seeded timelines, exact numbers</h2>
 * Same reasoning as {@code ActorMetricsIntegrationTest}: a duration asserted against
 * machine timestamps depends on how fast the machine ran, so the timelines are written
 * with explicit timestamps and every expected number is exact. The native INSERT is
 * not a way around the append-only rule of WIKI4AI-145 — that rule governs the
 * application's writes through the repository and the entity lifecycle, neither of
 * which this fixture uses.
 *
 * <h2>Rule 5b</h2>
 * Clean before AND after every test, children first. {@code work_item_changes} is
 * cleaned natively because this class writes it; so are the reservation ledger and
 * the availability tables of WIKI4AI-251, which the 262 tests seed.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("Project throughput per actor (WIKI4AI-247)")
class ProjectThroughputIntegrationTest {

    private static final String OWNER = "tpo_owner";
    private static final String STRANGER = "tpo_stranger";
    private static final String ADMIN = "tpo_admin";

    /** All fixtures are anchored here; the window is one hour starting at base. */
    private LocalDateTime base;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ProjectService projectService;
    @Autowired private ActorAvailabilityRepository actorAvailabilityRepository;
    @Autowired private ActorOverrideRepository actorOverrideRepository;
    @Autowired private ResourceRepository resourceRepository;
    @Autowired private ResourceAvailabilityRepository resourceAvailabilityRepository;

    private Long publicProjectId;
    private Long privateProjectId;
    private Long agentA;
    private Long agentB;
    private Long viewerActor;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        // Truncated to microseconds — what a TIMESTAMP(6) stores — so seeded
        // timestamps round-trip exactly.
        base = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS).minusHours(4);

        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveUser(ADMIN, Role.ADMIN);
        agentA = saveActor("tpo-agent-a", OWNER).getId();
        agentB = saveActor("tpo-agent-b", OWNER).getId();
        viewerActor = saveActor("tpo-viewer", OWNER).getId();

        publicProjectId = createProject("TPO Public", Project.VISIBILITY_PUBLIC, OWNER);
        privateProjectId = createProject("TPO Private", Project.VISIBILITY_PRIVATE, STRANGER);
        assign(publicProjectId, viewerActor, ProjectActor.ROLE_VIEWER);
        authenticate(OWNER, agentA);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM reservations");
        jdbcTemplate.execute("DELETE FROM actor_overrides");
        jdbcTemplate.execute("DELETE FROM actor_availability");
        jdbcTemplate.execute("DELETE FROM resource_overrides");
        jdbcTemplate.execute("DELETE FROM resource_availability");
        jdbcTemplate.execute("DELETE FROM resources");
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        jdbcTemplate.execute("DELETE FROM work_item_changes");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, STRANGER, ADMIN)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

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

    private Long createProject(String name, String visibility, String username) {
        return projectService.createProject(
                ProjectCreateDTO.builder().name(name).visibility(visibility).build(), username).getId();
    }

    private void assign(Long projectId, Long actorId, String role) {
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId).actorId(actorId).role(role).build());
    }

    private Long userIdOf(String username) {
        return userRepository.findByUsername(username).orElseThrow().getId();
    }

    private void authenticate(String username, Long actorId) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L, userIdOf(username), actorId,
                List.of("read", "write")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    /** A real item whose real events are replaced by a timeline this test chose. */
    private Long createItem(String title) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", publicProjectId);
        body.put("title", title);
        var result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        Long id = objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
        jdbcTemplate.update("DELETE FROM work_item_events WHERE work_item_id = ?", id);
        return id;
    }

    private void seed(Long itemId, Long actorId, String event, String fromStatus,
                      String toStatus, LocalDateTime at) {
        jdbcTemplate.update("INSERT INTO work_item_events (work_item_id, actor_id, event, "
                        + "from_status, to_status, payload, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                itemId, actorId, event, fromStatus, toStatus, "{}", Timestamp.valueOf(at));
    }

    private void seedMergedChange(Long itemId, long iid) {
        // WIKI4AI-262 counts a merged MR by when its merge was OBSERVED in the window,
        // so the timestamps are fixtures like every other timestamp here — CURRENT_
        // TIMESTAMP would fall outside a window anchored at now−4h and silently empty
        // the population the test is about. Default: created and observed inside.
        seedMergedChange(itemId, iid, base.plusSeconds(500), base.plusSeconds(700));
    }

    private void seedMergedChange(Long itemId, long iid, LocalDateTime createdAt,
                                  LocalDateTime updatedAt) {
        // Every NOT NULL column spelled out: the test profile builds the schema from
        // the entities, where the V30 SQL defaults do not exist — a native INSERT
        // must carry what @PrePersist would have set.
        jdbcTemplate.update("INSERT INTO work_item_changes (work_item_id, provider, project_ref, "
                        + "iid, target_branch, state, ci_status, has_conflicts, behind_main, "
                        + "created_at, updated_at) VALUES (?, 'gitlab', 'services/tpo-test', ?, "
                        + "'main', 'merged', 'success', FALSE, 0, ?, ?)",
                itemId, iid, Timestamp.valueOf(createdAt), Timestamp.valueOf(updatedAt));
    }

    /** The id of a change this test inserted natively — the trail's own natural key lookup. */
    private Long changeIdOf(long iid) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM work_item_changes WHERE iid = ?", Long.class, iid);
    }

    /** An event whose payload is not the empty object — the review_requested shape of 230. */
    private void seedWithPayload(Long itemId, Long actorId, String event, String payload,
                                 LocalDateTime at) {
        jdbcTemplate.update("INSERT INTO work_item_events (work_item_id, actor_id, event, "
                        + "from_status, to_status, payload, created_at) VALUES (?, ?, ?, NULL, NULL, ?, ?)",
                itemId, actorId, event, payload, Timestamp.valueOf(at));
    }

    /** A comment written by an actor — the activity WIKI4AI-262 starts work time from. */
    private void seedComment(Long itemId, Long authorActorId, String kind, LocalDateTime at) {
        jdbcTemplate.update("INSERT INTO work_item_comments (work_item_id, author_actor_id, "
                        + "kind, body, created_at) VALUES (?, ?, ?, 'note body', ?)",
                itemId, authorActorId, kind, Timestamp.valueOf(at));
    }

    private JsonNode getThroughput(String query) throws Exception {
        var result = mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/throughput" + query))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private static JsonNode rowFor(JsonNode body, long actorId) {
        for (JsonNode row : body.get("rows")) {
            if (row.path("actorId").asLong(-1) == actorId) {
                return row;
            }
        }
        throw new AssertionError("no row for actor " + actorId + " in " + body);
    }

    // ── The card's numbers ────────────────────────────────────────────────────

    @Test
    void closedItemsMedianCycleAndIdleComeFromTheTrail() throws Exception {
        long item = createItem("one cycle");
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base);
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_READY,
                WorkItem.STATUS_CLAIMED, base);
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_CLAIMED,
                WorkItem.STATUS_RUNNING, base.plusSeconds(60));
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(600));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));

        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("closedItems").asLong()).isEqualTo(1);
        assertThat(row.get("claimToDoneSamples").asLong()).isEqualTo(1);
        assertThat(row.get("claimToDoneMedianSeconds").asDouble()).isCloseTo(600.0, within(0.001));
        // The hold runs from the claim to the done transition: 600 s of the 3600 s
        // window are active, the rest is idle.
        assertThat(row.get("activeSeconds").asDouble()).isCloseTo(600.0, within(0.001));
        assertThat(row.get("idleSeconds").asDouble()).isCloseTo(3000.0, within(0.001));
        assertThat(row.get("actorHandle").asText()).isEqualTo("tpo-agent-a");
        assertThat(body.get("totals").get("closedItems").asLong()).isEqualTo(1);
        assertThat(body.get("group").asText()).isEqualTo("actor");
        // WIKI4AI-221: the naive window bounds carry a zone-explicit twin on the wire.
        assertThat(body.get("fromUtc").asText()).endsWith("Z");
        assertThat(body.get("toUtc").asText()).endsWith("Z");
    }

    @Test
    void mergedMrsComeFromWorkItemChangesAttributedToTheLastClaim() throws Exception {
        long item = createItem("two merged MRs");
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base);
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_READY,
                WorkItem.STATUS_CLAIMED, base);
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(600));
        seedMergedChange(item, 6);
        seedMergedChange(item, 7);

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        assertThat(rowFor(body, agentA).get("mergedMrs").asLong()).isEqualTo(2);
        assertThat(body.get("totals").get("mergedMrs").asLong()).isEqualTo(2);
    }

    @Test
    void overlappingHoldsAreUnionedNotSummed() throws Exception {
        long first = createItem("hold one");
        long second = createItem("hold two");
        seed(first, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(100));
        seed(second, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(200));
        seed(first, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(400));
        seed(second, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(500));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        // [100,400] ∪ [200,500] = [100,500]: 400 s busy, not 600 s.
        assertThat(rowFor(body, agentA).get("activeSeconds").asDouble())
                .isCloseTo(400.0, within(0.001));
    }

    @Test
    void holdOpenedBeforeTheWindowCountsFromTheWindowStart() throws Exception {
        long item = createItem("claimed before");
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.minusSeconds(1000));
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(200));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        // The window sees 200 s of the hold, not 1200 s; the cycle still spans the
        // whole claim→done distance because the claim is a fact of the trail.
        assertThat(row.get("activeSeconds").asDouble()).isCloseTo(200.0, within(0.001));
        assertThat(row.get("claimToDoneMedianSeconds").asDouble()).isCloseTo(1200.0, within(0.001));
    }

    @Test
    void doneOutsideTheWindowIsNotCounted() throws Exception {
        long item = createItem("done later");
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base);
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(7200));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("closedItems").asLong()).isZero();
        assertThat(row.get("claimToDoneSamples").asLong()).isZero();
        assertThat(row.get("claimToDoneMedianSeconds").isNull()).isTrue();
        // The hold is still open at the window end: it runs to the end of the window.
        assertThat(row.get("activeSeconds").asDouble()).isCloseTo(3600.0, within(0.001));
        assertThat(row.get("idleSeconds").asDouble()).isCloseTo(0.0, within(0.001));
    }

    @Test
    void medianOfEvenSampleCountIsTheMeanOfTheTwoMiddleValues() throws Exception {
        long fast = createItem("fast");
        long slow = createItem("slow");
        seed(fast, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base);
        seed(fast, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(100));
        seed(slow, agentB, WorkItemEvent.EVENT_CLAIMED, null, null, base);
        seed(slow, agentB, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(300));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        assertThat(body.get("totals").get("claimToDoneMedianSeconds").asDouble())
                .isCloseTo(200.0, within(0.001));
        assertThat(rowFor(body, agentB).get("closedItems").asLong()).isEqualTo(1);
    }

    @Test
    void workWithoutAnActorLandsInTheUnattributedRow() throws Exception {
        long item = createItem("no actor");
        seed(item, null, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(300));
        seedMergedChange(item, 9);

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode unattributed = null;
        for (JsonNode row : body.get("rows")) {
            if (row.get("actorId").isNull()) {
                unattributed = row;
            }
        }
        assertThat(unattributed).isNotNull();
        assertThat(unattributed.get("closedItems").asLong()).isEqualTo(1);
        assertThat(unattributed.get("mergedMrs").asLong()).isEqualTo(1);
    }

    // ── WIKI4AI-262: the three numbers that measured the wrong thing ──────────

    private void seedActorWindow(Long actorId, String days, LocalTime from, LocalTime to) {
        actorAvailabilityRepository.save(ActorAvailability.builder()
                .actorId(actorId).days(days).fromTime(from).toTime(to)
                .tz(ActorAvailability.DEFAULT_TZ).build());
    }

    @Test
    void workTimeRunsFromTheFirstActivityNotFromTheClaim() throws Exception {
        // The incident: an agent that claims only at the end still worked — the
        // comment at the start of the hour is the trail's proof.
        long item = createItem("claimed at the end");
        seedComment(item, agentA, WorkItemComment.KIND_NOTE, base.plusSeconds(10));
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(3590));
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(3600));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("closedItems").asLong()).isEqualTo(1);
        assertThat(row.get("claimToDoneSamples").asLong()).isEqualTo(1);
        assertThat(row.get("claimToDoneReliableSamples").asLong()).isEqualTo(1);
        assertThat(row.get("claimToDoneUnreliableSamples").asLong()).isZero();
        // 3590 s of work, not the 10 s between claim and done.
        assertThat(row.get("claimToDoneMedianSeconds").asDouble()).isCloseTo(3590.0, within(0.001));
    }

    @Test
    void runningTransitionAndChangeRegistrationAreActivityToo() throws Exception {
        long first = createItem("running early");
        seed(first, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_CLAIMED,
                WorkItem.STATUS_RUNNING, base.plusSeconds(300));
        seed(first, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(3500));
        seed(first, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(3600));

        long second = createItem("change registered early");
        seedWithPayload(second, agentA, WorkItemEvent.EVENT_REVIEW_REQUESTED,
                "{\"changeId\":999}", base.plusSeconds(200));
        seed(second, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(3500));
        seed(second, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(3600));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("claimToDoneSamples").asLong()).isEqualTo(2);
        // [3300, 3400] — each cycle starts at its first activity, not at its claim.
        assertThat(row.get("claimToDoneMedianSeconds").asDouble()).isCloseTo(3350.0, within(0.001));
    }

    @Test
    void anotherActorsCommentDoesNotStartThisActorsClock() throws Exception {
        long item = createItem("someone else talked");
        seedComment(item, agentB, WorkItemComment.KIND_NOTE, base.plusSeconds(10));
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(3590));
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(3600));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        // agentB's comment is agentB's activity; agentA's cycle is the 10 s it really was.
        assertThat(row.get("claimToDoneSamples").asLong()).isEqualTo(1);
        assertThat(row.get("claimToDoneUnreliableSamples").asLong()).isEqualTo(1);
        assertThat(row.get("claimToDoneReliableSamples").asLong()).isZero();
        assertThat(row.get("claimToDoneMedianSeconds").isNull()).isTrue();
        // A comment alone is not a row: agentB has no closed item, no hold, no MR.
        assertThat(body.get("rows")).hasSize(1);
    }

    @Test
    void shortSamplesAreFlaggedUnreliableAndExcludedFromTheMedian() throws Exception {
        // The incident's 1.4 s median: a claim made moments before done measures the
        // transition, not the work. It is counted, flagged, and kept out of the median.
        long quick = createItem("claim just before done");
        seed(quick, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(100));
        seed(quick, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(101));
        long real = createItem("a real cycle");
        seed(real, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(100));
        seed(real, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(700));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("claimToDoneSamples").asLong()).isEqualTo(2);
        assertThat(row.get("claimToDoneReliableSamples").asLong()).isEqualTo(1);
        assertThat(row.get("claimToDoneUnreliableSamples").asLong()).isEqualTo(1);
        // The median is the reliable sample alone — the 1 s sample cannot bend it.
        assertThat(row.get("claimToDoneMedianSeconds").asDouble()).isCloseTo(600.0, within(0.001));
        assertThat(body.get("totals").get("claimToDoneReliableSamples").asLong()).isEqualTo(1);
        assertThat(body.get("totals").get("claimToDoneUnreliableSamples").asLong()).isEqualTo(1);
    }

    @Test
    void agentOutsideItsAvailabilityWindowIsOfflineNotIdle() throws Exception {
        // The incident: demo-pc-207 was switched off per its schedule, and the
        // director's report read the whole window as idle the agent could have used.
        seedActorWindow(agentB, "Mon-Sun",
                base.toLocalTime().plusHours(2), base.toLocalTime().plusHours(3));
        long item = createItem("worked while the machine was scheduled off");
        seed(item, agentB, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(100));
        seed(item, agentB, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(700));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentB);
        assertThat(row.get("closedItems").asLong()).isEqualTo(1);
        // activeSeconds keeps the WIKI4AI-239 rule untouched…
        assertThat(row.get("activeSeconds").asDouble()).isCloseTo(600.0, within(0.001));
        // …and the rest of the window is offline, not idle: the availability window
        // [base+2h, base+3h] does not touch [base, base+1h] at all.
        assertThat(row.get("availableSeconds").asDouble()).isCloseTo(0.0, within(0.001));
        assertThat(row.get("idleSeconds").asDouble()).isCloseTo(0.0, within(0.001));
        assertThat(row.get("offlineSeconds").asDouble()).isCloseTo(3600.0, within(0.001));
        assertThat(body.get("totals").get("offlineSeconds").asDouble()).isCloseTo(3600.0, within(0.001));
    }

    @Test
    void agentInsideItsAvailabilityWindowKeepsThePreTwentySixtyTwoIdle() throws Exception {
        seedActorWindow(agentA, "Mon-Sun",
                base.toLocalTime().minusHours(1), base.toLocalTime().plusHours(2));
        long item = createItem("worked inside the window");
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(100));
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(700));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("availableSeconds").asDouble()).isCloseTo(3600.0, within(0.001));
        assertThat(row.get("offlineSeconds").asDouble()).isCloseTo(0.0, within(0.001));
        assertThat(row.get("idleSeconds").asDouble()).isCloseTo(3000.0, within(0.001));
    }

    @Test
    void anOverrideOffMakesTheActorOfflineForItsWindow() throws Exception {
        seedActorWindow(agentA, "Mon-Sun",
                base.toLocalTime().minusHours(1), base.toLocalTime().plusHours(2));
        actorOverrideRepository.save(ActorOverride.builder()
                .actorId(agentA)
                .fromAt(base.minusSeconds(600)).toAt(base.plusSeconds(7200))
                .mode(ActorOverride.MODE_OFF).state(ActorOverride.STATE_OPEN)
                .note("backup").build());
        long item = createItem("worked during a maintenance override");
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(100));
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(700));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        // The effective window is recurring + overrides — the same computation the
        // claim gate of WIKI4AI-251 MR2 makes, so the two can never disagree.
        assertThat(row.get("availableSeconds").asDouble()).isCloseTo(0.0, within(0.001));
        assertThat(row.get("offlineSeconds").asDouble()).isCloseTo(3600.0, within(0.001));
        assertThat(row.get("idleSeconds").asDouble()).isCloseTo(0.0, within(0.001));
        assertThat(row.get("activeSeconds").asDouble()).isCloseTo(600.0, within(0.001));
    }

    @Test
    void withoutAnActorWindowTheMachinesWindowDecidesOffline() throws Exception {
        // The fallback the card names: an agent runs on a machine, and the machine's
        // schedule is the agent's schedule — read through the reservation ledger.
        Resource machine = resourceRepository.save(Resource.builder()
                .key("tpo-pc-207").name("demo-pc-207").kind("machine")
                .capacity(1).activeSlots(0).enabled(true).build());
        resourceAvailabilityRepository.save(ResourceAvailability.builder()
                .resourceId(machine.getId()).days("Mon-Sun")
                .fromTime(base.toLocalTime().plusHours(2)).toTime(base.toLocalTime().plusHours(3))
                .tz(ActorAvailability.DEFAULT_TZ).build());
        // created_at explicit: @PrePersist would stamp NOW, which is after this
        // window's end (now−3h) and would make the reservation say nothing about it.
        jdbcTemplate.update("INSERT INTO reservations (resource_id, actor_id, work_item_id, "
                        + "slots, reason, expires_at, released_at, created_at) "
                        + "VALUES (?, ?, NULL, 1, 'build slot', ?, NULL, ?)",
                machine.getId(), agentB,
                Timestamp.valueOf(base.plusSeconds(7200)),
                Timestamp.valueOf(base.minusSeconds(100)));
        long item = createItem("agent without its own schedule");
        seed(item, agentB, WorkItemEvent.EVENT_CLAIMED, null, null, base.plusSeconds(100));
        seed(item, agentB, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(700));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentB);
        assertThat(row.get("availableSeconds").asDouble()).isCloseTo(0.0, within(0.001));
        assertThat(row.get("offlineSeconds").asDouble()).isCloseTo(3600.0, within(0.001));
        assertThat(row.get("idleSeconds").asDouble()).isCloseTo(0.0, within(0.001));
    }

    @Test
    void mergedMrsCountWhenObservedInTheWindowAndSayWhoRegisteredThem() throws Exception {
        long item = createItem("three merged MRs");
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, null, null, base);
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_READY,
                WorkItem.STATUS_CLAIMED, base);
        seed(item, agentA, WorkItemEvent.EVENT_STATUS_CHANGED, WorkItem.STATUS_RUNNING,
                WorkItem.STATUS_DONE, base.plusSeconds(600));
        seedMergedChange(item, 11, base.plusSeconds(500), base.plusSeconds(700));   // observed inside
        seedMergedChange(item, 12, base.plusSeconds(500), base.plusSeconds(5000));  // observed outside
        seedMergedChange(item, 13, base.minusSeconds(1000), base.plusSeconds(800)); // late mirror
        seedWithPayload(item, agentB, WorkItemEvent.EVENT_REVIEW_REQUESTED,
                "{\"changeId\":" + changeIdOf(11) + "}", base.plusSeconds(550));

        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode holder = rowFor(body, agentA);
        // The MR observed outside the window is not counted at all; the one registered
        // before it but observed merged inside it is counted and flagged.
        assertThat(holder.get("mergedMrs").asLong()).isEqualTo(2);
        assertThat(holder.get("mergedMrsLateMirror").asLong()).isEqualTo(1);
        assertThat(holder.get("mergedMrsAuthored").asLong()).isZero();
        // The author view: agentB registered change 11 — the trail's closest thing to
        // an author, and the divergence from the holder is exactly what the card asked
        // to see. (The merge actor itself is not persisted anywhere; this service does
        // not invent one.)
        JsonNode author = rowFor(body, agentB);
        assertThat(author.get("mergedMrs").asLong()).isZero();
        assertThat(author.get("mergedMrsAuthored").asLong()).isEqualTo(1);
        JsonNode unattributed = null;
        for (JsonNode row : body.get("rows")) {
            if (row.get("actorId").isNull()) {
                unattributed = row;
            }
        }
        assertThat(unattributed).isNotNull();
        assertThat(unattributed.get("mergedMrsAuthored").asLong()).isEqualTo(1);
        assertThat(body.get("totals").get("mergedMrs").asLong()).isEqualTo(2);
        assertThat(body.get("totals").get("mergedMrsAuthored").asLong()).isEqualTo(2);
        assertThat(body.get("totals").get("mergedMrsLateMirror").asLong()).isEqualTo(1);
    }

    @Test
    void offsetAndZWindowBoundsAreAcceptedAndMeanTheInstantTheyName() throws Exception {
        authenticate(OWNER, agentA);
        // The incident's call: a zone-explicit rendering fed back into a door whose
        // own answer is zone-explicit. Same instant, offset spelling — accepted, and
        // normalized to the UTC wall clock the window has always been. (MockMvc hands
        // the query string through undecoded, which is exactly what Tomcat hands the
        // controller after decoding the MCP's %2B back to '+'.)
        String plusFrom = base.plusHours(2).atOffset(ZoneOffset.ofHours(2)).toString();
        String plusTo = base.plusSeconds(3600).plusHours(2).atOffset(ZoneOffset.ofHours(2)).toString();
        JsonNode body = getThroughput("?from=" + plusFrom + "&to=" + plusTo);
        // Parsed back rather than string-compared: the assertion is about the instant,
        // not about how Jackson happens to render a zero second.
        assertThat(LocalDateTime.parse(body.get("from").asText())).isEqualTo(base);
        assertThat(LocalDateTime.parse(body.get("to").asText())).isEqualTo(base.plusSeconds(3600));

        String zFrom = base.atOffset(ZoneOffset.UTC).toString();
        body = getThroughput("?from=" + zFrom);
        assertThat(LocalDateTime.parse(body.get("from").asText())).isEqualTo(base);

        // The old spellings still work: naive date-time, and bare dates.
        body = getThroughput("?from=" + base + "&to=" + base.plusSeconds(3600));
        assertThat(LocalDateTime.parse(body.get("from").asText())).isEqualTo(base);
        body = getThroughput("?from=" + base.toLocalDate() + "&to=" + base.toLocalDate());
        assertThat(LocalDateTime.parse(body.get("from").asText()))
                .isEqualTo(base.toLocalDate().atStartOfDay());
        assertThat(LocalDateTime.parse(body.get("to").asText()))
                .isEqualTo(base.toLocalDate().atTime(23, 59, 59, 999_999_999));
    }

    // ── Access and request shape ──────────────────────────────────────────────

    @Test
    void viewerRoleMayReadTheStrangerMayNot() throws Exception {
        authenticate(OWNER, viewerActor);
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/throughput"))
                .andExpect(status().isOk());

        Long strangerActor = saveActor("tpo-stranger-agent", STRANGER).getId();
        authenticate(STRANGER, strangerActor);
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/throughput"))
                .andExpect(status().isForbidden());
    }

    @Test
    void foreignPrivateProjectIsFourOhFour() throws Exception {
        authenticate(OWNER, agentA);
        mockMvc.perform(get("/api/v1/projects/" + privateProjectId + "/throughput"))
                .andExpect(status().isNotFound());
    }

    @Test
    void badWindowAndUnknownGroupAreFourHundredNamingTheParameter() throws Exception {
        authenticate(OWNER, agentA);
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/throughput")
                        .param("from", base.toString()).param("to", base.minusSeconds(1).toString()))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/throughput")
                        .param("from", "not-a-date"))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.message").value(org.hamcrest.Matchers.containsString("from")));
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/throughput")
                        .param("group", "day"))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.message").value(org.hamcrest.Matchers.containsString("group")));
    }

    @Test
    void emptyProjectAnswersZerosNotFourOhFour() throws Exception {
        authenticate(OWNER, agentA);
        JsonNode body = getThroughput("");
        assertThat(body.get("rows")).isEmpty();
        assertThat(body.get("totals").get("closedItems").asLong()).isZero();
    }
}
