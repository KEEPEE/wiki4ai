package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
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
 * The flow metrics of WIKI4AI-270: claim→merge, question→answer and
 * review_requested→review, per actor, over a window — derived from
 * {@code work_item_events}, {@code work_item_comments} (with the V32
 * {@code answers_question_id} link) and {@code work_item_changes}, with no stored
 * state and no migration.
 *
 * <h2>Seeded timelines, exact numbers</h2>
 * Same reasoning as {@code ProjectThroughputIntegrationTest}: a duration asserted
 * against machine timestamps depends on how fast the machine ran, so the timelines
 * are written with explicit timestamps and every expected number is exact. The
 * native INSERT is not a way around the append-only rule of WIKI4AI-145 — that rule
 * governs the application's writes through the repository and the entity lifecycle,
 * neither of which this fixture uses.
 *
 * <h2>Rule 5b</h2>
 * Clean before AND after every test, children first. {@code work_item_changes} and
 * {@code work_item_comments} are cleaned natively because this class writes both.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("Project flow metrics per actor (WIKI4AI-270)")
class ProjectFlowMetricsIntegrationTest {

    private static final String OWNER = "fmo_owner";
    private static final String STRANGER = "fmo_stranger";
    private static final String ADMIN = "fmo_admin";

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
        // timestamps round-trip exactly. Anchored in the past so a deadline a few
        // minutes after the fixtures is a deadline that has actually passed.
        base = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS).minusHours(4);

        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveUser(ADMIN, Role.ADMIN);
        agentA = saveActor("fmo-agent-a", OWNER).getId();
        agentB = saveActor("fmo-agent-b", OWNER).getId();
        viewerActor = saveActor("fmo-viewer", OWNER).getId();

        publicProjectId = createProject("FMO Public", Project.VISIBILITY_PUBLIC, OWNER);
        privateProjectId = createProject("FMO Private", Project.VISIBILITY_PRIVATE, STRANGER);
        assign(publicProjectId, viewerActor, ProjectActor.ROLE_VIEWER);
        authenticate(OWNER, agentA);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    private void cleanState() {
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

    private void seed(Long itemId, Long actorId, String event, LocalDateTime at) {
        jdbcTemplate.update("INSERT INTO work_item_events (work_item_id, actor_id, event, "
                        + "from_status, to_status, payload, created_at) VALUES (?, ?, ?, NULL, NULL, '{}', ?)",
                itemId, actorId, event, Timestamp.valueOf(at));
    }

    /** An event whose payload is spelled out — the review_requested shape of 230. */
    private void seedWithPayload(Long itemId, Long actorId, String event, String payload, LocalDateTime at) {
        jdbcTemplate.update("INSERT INTO work_item_events (work_item_id, actor_id, event, "
                        + "from_status, to_status, payload, created_at) VALUES (?, ?, ?, NULL, NULL, ?, ?)",
                itemId, actorId, event, payload, Timestamp.valueOf(at));
    }

    private void seedMergedChange(Long itemId, long iid, LocalDateTime createdAt, LocalDateTime updatedAt) {
        // WIKI4AI-262 counts a merge by when it was OBSERVED, so the timestamps are
        // fixtures like every other timestamp here. Every NOT NULL column spelled
        // out: the test profile builds the schema from the entities, where the V30
        // SQL defaults do not exist.
        jdbcTemplate.update("INSERT INTO work_item_changes (work_item_id, provider, project_ref, "
                        + "iid, target_branch, state, ci_status, has_conflicts, behind_main, "
                        + "created_at, updated_at) VALUES (?, 'gitlab', 'services/fmo-test', ?, "
                        + "'main', 'merged', 'success', FALSE, 0, ?, ?)",
                itemId, iid, Timestamp.valueOf(createdAt), Timestamp.valueOf(updatedAt));
    }

    /** A comment with a payload; returns its id so an answer can name the question. */
    private Long seedComment(Long itemId, Long authorActorId, String kind, String payload, LocalDateTime at) {
        jdbcTemplate.update("INSERT INTO work_item_comments (work_item_id, author_actor_id, "
                        + "kind, body, payload, created_at) VALUES (?, ?, ?, 'comment body', ?, ?)",
                itemId, authorActorId, kind, payload, Timestamp.valueOf(at));
        return jdbcTemplate.queryForObject("SELECT id FROM work_item_comments "
                        + "WHERE work_item_id = ? AND kind = ? AND created_at = ?",
                Long.class, itemId, kind, Timestamp.valueOf(at));
    }

    /** A decision answering a question through the V32 column. */
    private void seedDecisionAnswer(Long itemId, Long authorActorId, Long questionId, LocalDateTime at) {
        jdbcTemplate.update("INSERT INTO work_item_comments (work_item_id, author_actor_id, "
                        + "kind, body, payload, answers_question_id, created_at) "
                        + "VALUES (?, ?, 'decision', 'answered', '{}', ?, ?)",
                itemId, authorActorId, questionId, Timestamp.valueOf(at));
    }

    /**
     * A decision answering a question through the payload key only — the fact as its
     * author wrote it, with the derived column left null, the fallback the service
     * documents.
     */
    private void seedDecisionPayloadAnswer(Long itemId, Long authorActorId, Long questionId, LocalDateTime at) {
        jdbcTemplate.update("INSERT INTO work_item_comments (work_item_id, author_actor_id, "
                        + "kind, body, payload, answers_question_id, created_at) "
                        + "VALUES (?, ?, 'decision', 'answered', ?, NULL, ?)",
                itemId, authorActorId, "{\"answers_question_id\":" + questionId + "}", Timestamp.valueOf(at));
    }

    private JsonNode getFlow(String query) throws Exception {
        var result = mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/flow-metrics" + query))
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

    private static void assertNoRow(JsonNode body, long actorId) {
        for (JsonNode row : body.get("rows")) {
            if (row.path("actorId").asLong(-1) == actorId) {
                throw new AssertionError("unexpected row for actor " + actorId + " in " + body);
            }
        }
    }

    // ── Metric 1: claim → merge ───────────────────────────────────────────────

    @Test
    void claimToMergeFiveSamplesKnownMedianAndP90OpenCardsExcludedLateMirrorFlagged() throws Exception {
        // Five merged cards: durations 100, 200, 300, 400, 500 — median 300, and the
        // nearest-rank p90 of five samples is the largest, 500. The sixth card is
        // claimed but never merged: an open card is not a wait anyone measured.
        long i1 = createItem("merge in 100");
        long i2 = createItem("merge in 200");
        long i3 = createItem("merge in 300");
        long i4 = createItem("merge in 400");
        long i5 = createItem("late mirror");
        long i6 = createItem("open card, no merge");
        for (long item : List.of(i1, i2, i3, i4, i5, i6)) {
            seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, base);
        }
        seedMergedChange(i1, 11, base.plusSeconds(50), base.plusSeconds(100));
        seedMergedChange(i2, 12, base.plusSeconds(150), base.plusSeconds(200));
        seedMergedChange(i3, 13, base.plusSeconds(250), base.plusSeconds(300));
        seedMergedChange(i4, 14, base.plusSeconds(350), base.plusSeconds(400));
        // Registered before the window, its merge only observed inside it: counted,
        // and flagged as a retroactive mirror (the WIKI4AI-262 convention).
        seedMergedChange(i5, 15, base.minusSeconds(1000), base.plusSeconds(500));

        authenticate(OWNER, agentA);
        JsonNode body = getFlow("?from=" + base + "&to=" + base.plusSeconds(3600));

        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("actorHandle").asText()).isEqualTo("fmo-agent-a");
        assertThat(row.get("claimToMergeSamples").asLong()).isEqualTo(5);
        assertThat(row.get("claimToMergeMedianSeconds").asDouble()).isCloseTo(300.0, within(0.001));
        assertThat(row.get("claimToMergeP90Seconds").asDouble()).isCloseTo(500.0, within(0.001));
        assertThat(row.get("claimToMergeLateMirrorSamples").asLong()).isEqualTo(1);

        JsonNode totals = body.get("totals");
        assertThat(totals.get("claimToMergeSamples").asLong()).isEqualTo(5);
        assertThat(totals.get("claimToMergeMedianSeconds").asDouble()).isCloseTo(300.0, within(0.001));
        assertThat(totals.get("claimToMergeP90Seconds").asDouble()).isCloseTo(500.0, within(0.001));
        assertThat(totals.get("claimToMergeLateMirrorSamples").asLong()).isEqualTo(1);
        assertThat(totals.get("actorCount").asLong()).isEqualTo(1);
    }

    @Test
    void lastMergedChangeEndsTheCycleAndClaimBeforeWindowStillCounts() throws Exception {
        // Two merged changes on one card: the LAST one observed in the window ends
        // the cycle (300 s), not the first (100 s).
        long item = createItem("two merged changes");
        seed(item, agentA, WorkItemEvent.EVENT_CLAIMED, base);
        seedMergedChange(item, 21, base.plusSeconds(50), base.plusSeconds(100));
        seedMergedChange(item, 22, base.plusSeconds(250), base.plusSeconds(300));

        // A claim that precedes the window still yields a sample: the merge
        // observation anchors the window, the claim is a fact of the trail — the
        // same rule WIKI4AI-262 states for claim→done.
        long before = createItem("claimed before the window");
        seed(before, agentA, WorkItemEvent.EVENT_CLAIMED, base.minusSeconds(1000));
        seedMergedChange(before, 23, base.plusSeconds(100), base.plusSeconds(200));

        authenticate(OWNER, agentA);
        JsonNode body = getFlow("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("claimToMergeSamples").asLong()).isEqualTo(2);
        // samples [300, 1200]: median (300+1200)/2 = 750, nearest-rank p90 = 1200.
        assertThat(row.get("claimToMergeMedianSeconds").asDouble()).isCloseTo(750.0, within(0.001));
        assertThat(row.get("claimToMergeP90Seconds").asDouble()).isCloseTo(1200.0, within(0.001));
        assertThat(row.get("claimToMergeLateMirrorSamples").asLong()).isZero();
    }

    @Test
    void mergeObservedOutsideTheWindowIsNotSampledAndNoSamplesMeansNull() throws Exception {
        long after = createItem("merged after the window");
        seed(after, agentA, WorkItemEvent.EVENT_CLAIMED, base);
        seedMergedChange(after, 31, base.plusSeconds(5000), base.plusSeconds(7200)); // observed outside
        long before = createItem("observed before the window");
        seed(before, agentA, WorkItemEvent.EVENT_CLAIMED, base.minusSeconds(3000));
        seedMergedChange(before, 32, base.minusSeconds(2000), base.minusSeconds(100)); // observed before

        authenticate(OWNER, agentA);
        JsonNode body = getFlow("?from=" + base + "&to=" + base.plusSeconds(3600));
        assertThat(body.get("rows")).isEmpty();
        JsonNode totals = body.get("totals");
        assertThat(totals.get("claimToMergeSamples").asLong()).isZero();
        // No sample is no median: null, not 0 — 0 would claim a wait of zero length.
        assertThat(totals.get("claimToMergeMedianSeconds").isNull()).isTrue();
        assertThat(totals.get("claimToMergeP90Seconds").isNull()).isTrue();
    }

    // ── Metric 2: question → answer ───────────────────────────────────────────

    @Test
    void questionAnsweredByDecisionIsSampledForItsAuthor() throws Exception {
        // The answer through the V32 column: wait 300 s. The answer through the
        // payload key with the column left null: wait 400 s. Both are attributed to
        // the AUTHOR of the question — the one who waits is the one who asked — and
        // the decision's author gets no sample of this metric.
        long item1 = createItem("answered by column");
        Long q1 = seedComment(item1, agentA, WorkItemCommentKind.QUESTION,
                "{\"blocking\":true,\"default_if_no_answer\":\"ship it\"}", base.plusSeconds(100));
        seedDecisionAnswer(item1, agentB, q1, base.plusSeconds(400));

        long item2 = createItem("answered by payload");
        Long q2 = seedComment(item2, agentA, WorkItemCommentKind.QUESTION, "{}", base.plusSeconds(100));
        seedDecisionPayloadAnswer(item2, agentB, q2, base.plusSeconds(500));

        authenticate(OWNER, agentA);
        JsonNode body = getFlow("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("questionWaitSamples").asLong()).isEqualTo(2);
        assertThat(row.get("questionWaitMedianSeconds").asDouble()).isCloseTo(350.0, within(0.001));
        assertThat(row.get("questionWaitP90Seconds").asDouble()).isCloseTo(400.0, within(0.001));
        assertThat(row.get("questionWaitExpiredSamples").asLong()).isZero();
        assertNoRow(body, agentB);
    }

    @Test
    void expiredQuestionEndsOnItsDeadlineOpenQuestionsAreNotSampled() throws Exception {
        // A question with a deadline and no answer: the wait ends on the deadline
        // (600 s) and the sample is flagged as expired. A question with no deadline
        // and no answer is open — not sampled. A question whose deadline has not
        // arrived is open too: an expiry that has not happened is not a fact.
        long expired = createItem("deadline passed unanswered");
        seedComment(expired, agentA, WorkItemCommentKind.QUESTION,
                "{\"deadline\":\"" + base.plusSeconds(700) + "\"}", base.plusSeconds(100));
        long open = createItem("no deadline no answer");
        seedComment(open, agentA, WorkItemCommentKind.QUESTION, "{}", base.plusSeconds(100));
        long future = createItem("deadline in the future");
        seedComment(future, agentA, WorkItemCommentKind.QUESTION,
                "{\"deadline\":\"" + base.plusDays(10) + "\"}", base.plusSeconds(100));

        authenticate(OWNER, agentA);
        JsonNode body = getFlow("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("questionWaitSamples").asLong()).isEqualTo(1);
        assertThat(row.get("questionWaitMedianSeconds").asDouble()).isCloseTo(600.0, within(0.001));
        assertThat(row.get("questionWaitP90Seconds").asDouble()).isCloseTo(600.0, within(0.001));
        assertThat(row.get("questionWaitExpiredSamples").asLong()).isEqualTo(1);
    }

    // ── Metric 3: review_requested → review ───────────────────────────────────

    @Test
    void reviewRequestedPairsWithTheNearestFollowingReviewOneCommentSatisfiesOneEvent() throws Exception {
        // item1: one request, one review → 300 s.
        // item2: one request, no review → open, not sampled.
        // item3: two requests, one review → the FIRST request pairs with it (400 s),
        // the second stays open; one review comment satisfies exactly one event.
        long item1 = createItem("review answered");
        seedWithPayload(item1, agentA, WorkItemEvent.EVENT_REVIEW_REQUESTED, "{}", base.plusSeconds(100));
        seedComment(item1, agentB, WorkItemCommentKind.REVIEW, "{\"verdict\":\"ok\"}", base.plusSeconds(400));

        long item2 = createItem("review never answered");
        seedWithPayload(item2, agentA, WorkItemEvent.EVENT_REVIEW_REQUESTED, "{}", base.plusSeconds(100));

        long item3 = createItem("two requests one review");
        seedWithPayload(item3, agentA, WorkItemEvent.EVENT_REVIEW_REQUESTED, "{}", base.plusSeconds(100));
        seedWithPayload(item3, agentA, WorkItemEvent.EVENT_REVIEW_REQUESTED, "{}", base.plusSeconds(200));
        seedComment(item3, agentB, WorkItemCommentKind.REVIEW, "{\"verdict\":\"ok\"}", base.plusSeconds(500));

        authenticate(OWNER, agentA);
        JsonNode body = getFlow("?from=" + base + "&to=" + base.plusSeconds(3600));
        JsonNode row = rowFor(body, agentA);
        assertThat(row.get("reviewWaitSamples").asLong()).isEqualTo(2);
        assertThat(row.get("reviewWaitMedianSeconds").asDouble()).isCloseTo(350.0, within(0.001));
        assertThat(row.get("reviewWaitP90Seconds").asDouble()).isCloseTo(400.0, within(0.001));
        // The reviewer wrote the comments; the wait belongs to the requester.
        assertNoRow(body, agentB);
    }

    // ── Access and request shape (the throughput conventions, restated) ───────

    @Test
    void viewerRoleMayReadTheStrangerMayNot() throws Exception {
        authenticate(OWNER, viewerActor);
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/flow-metrics"))
                .andExpect(status().isOk());

        Long strangerActor = saveActor("fmo-stranger-agent", STRANGER).getId();
        authenticate(STRANGER, strangerActor);
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/flow-metrics"))
                .andExpect(status().isForbidden());
    }

    @Test
    void foreignPrivateProjectIsFourOhFour() throws Exception {
        authenticate(OWNER, agentA);
        mockMvc.perform(get("/api/v1/projects/" + privateProjectId + "/flow-metrics"))
                .andExpect(status().isNotFound());
    }

    @Test
    void badWindowAndUnknownGroupAreFourHundredNamingTheParameter() throws Exception {
        authenticate(OWNER, agentA);
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/flow-metrics")
                        .param("from", base.toString()).param("to", base.minusSeconds(1).toString()))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/flow-metrics")
                        .param("from", "not-a-date"))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.message").value(org.hamcrest.Matchers.containsString("from")));
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/flow-metrics")
                        .param("group", "day"))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.message").value(org.hamcrest.Matchers.containsString("group")));
    }

    @Test
    void offsetAndZWindowBoundsAreAcceptedAndMeanTheInstantTheyName() throws Exception {
        authenticate(OWNER, agentA);
        String plusFrom = base.plusHours(2).atOffset(ZoneOffset.ofHours(2)).toString();
        String plusTo = base.plusSeconds(3600).plusHours(2).atOffset(ZoneOffset.ofHours(2)).toString();
        JsonNode body = getFlow("?from=" + plusFrom + "&to=" + plusTo);
        assertThat(LocalDateTime.parse(body.get("from").asText())).isEqualTo(base);
        assertThat(LocalDateTime.parse(body.get("to").asText())).isEqualTo(base.plusSeconds(3600));

        String zFrom = base.atOffset(ZoneOffset.UTC).toString();
        body = getFlow("?from=" + zFrom);
        assertThat(LocalDateTime.parse(body.get("from").asText())).isEqualTo(base);

        // The old spellings still work: naive date-time, and bare dates.
        body = getFlow("?from=" + base + "&to=" + base.plusSeconds(3600));
        assertThat(LocalDateTime.parse(body.get("from").asText())).isEqualTo(base);
        body = getFlow("?from=" + base.toLocalDate() + "&to=" + base.toLocalDate());
        assertThat(LocalDateTime.parse(body.get("from").asText()))
                .isEqualTo(base.toLocalDate().atStartOfDay());
        assertThat(LocalDateTime.parse(body.get("to").asText()))
                .isEqualTo(base.toLocalDate().atTime(23, 59, 59, 999_999_999));
    }

    @Test
    void emptyProjectAnswersZerosNotFourOhFour() throws Exception {
        authenticate(OWNER, agentA);
        JsonNode body = getFlow("");
        assertThat(body.get("rows")).isEmpty();
        assertThat(body.get("totals").get("claimToMergeSamples").asLong()).isZero();
        assertThat(body.get("totals").get("questionWaitSamples").asLong()).isZero();
        assertThat(body.get("totals").get("reviewWaitSamples").asLong()).isZero();
        assertThat(body.get("totals").get("questionWaitMedianSeconds").isNull()).isTrue();
        assertThat(body.get("totals").get("reviewWaitP90Seconds").isNull()).isTrue();
    }

    /** The comment kinds, spelled through the model constants where they exist. */
    private static final class WorkItemCommentKind {
        static final String QUESTION = com.wiki4ai.model.WorkItemComment.KIND_QUESTION;
        static final String REVIEW = com.wiki4ai.model.WorkItemComment.KIND_REVIEW;
    }
}
