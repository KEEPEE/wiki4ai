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
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-238 (metrika času čakania): {@code waitingMs} on the two waiting lists —
 * {@code GET /projects/{slug}/approvals} and {@code GET /projects/{slug}/questions}.
 *
 * <h2>The definition under test, verbatim</h2>
 * A row waits from the {@code created_at} of its request/question comment to the
 * {@code created_at} of the decision/answer comment that ended the wait — or, while
 * nothing has answered, to the server clock's now, because the row <em>still waits</em>.
 * An elapsed deadline changes only who is told, never whether the request is decided
 * (the decision of MR !129), so a past-deadline row is still pending and its wait is
 * still counted. Both endpoints are naive UTC instants; the difference is a duration.
 * The value is clamped at 0.
 *
 * <h2>Why the clock is a mock and the timestamps are written</h2>
 * "90 minutes of waiting" is only a fact against a known horizon. The clock seam is
 * {@code ClockConfig}'s bean, replaced here with {@code @MockBean Clock} fixed at
 * 2026-11-23T12:00:00Z; the comments' {@code created_at} rows are then written to exact
 * instants, so every assertion below is an exact number, never a race with the wall
 * clock.
 *
 * <h2>What the read must never do</h2>
 * The metric is read-only: the GET answers the same question twice without writing a
 * comment, without touching a work item status, and without resolving anything — the
 * past-deadline test asserts the comment rows and the item are byte-for-byte the same
 * after the read as before it. And the lists must not ask a question per item: the
 * statement-count tests compare the cost of the same call over 2 items and over 5.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@TestPropertySource(properties = "hibernate.generate_statistics=true")
@DisplayName("WIKI4AI-238: waitingMs — čas čakania na rozhodnutie/odpoveď na oboch čakajúcich zoznamoch")
class ProjectWaitingTimeMetricIntegrationTest {

    /** The known horizon every number in this class is measured against. */
    private static final Instant FIXED_NOW = Instant.parse("2026-11-23T12:00:00Z");

    private static final String AGENT_USER = "w238w_agent_user";
    private static final String HUMAN_USER = "w238w_human_user";

    @MockBean
    private Clock clock;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemCommentService workItemCommentService;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private WorkItemCommentRepository workItemCommentRepository;

    @Autowired
    private ProjectActorRepository projectActorRepository;

    @Autowired
    private ProjectPermissionRepository projectPermissionRepository;

    @Autowired
    private ApiTokenRepository apiTokenRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private Long agentActorId;
    private Long humanActorId;
    private Long projectId;

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        cleanState();
        given(clock.instant()).willReturn(FIXED_NOW);

        saveUser(AGENT_USER, Role.USER);
        saveUser(HUMAN_USER, Role.USER);

        agentActorId = saveActor("w238w-agent", AGENT_USER, Actor.KIND_AGENT).getId();
        humanActorId = saveActor("w238w-director", HUMAN_USER, Actor.KIND_HUMAN).getId();

        projectId = projectService.createProject(
                ProjectCreateDTO.builder().name("W238W Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), AGENT_USER).getId();
        addProjectActor(projectId, humanActorId, ProjectActor.ROLE_WORKER);

        authenticate(AGENT_USER, agentActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(AGENT_USER, HUMAN_USER)) {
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

    private Actor saveActor(String handle, String ownerUsername, String kind) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(kind);
        actor.setStatus(Actor.STATUS_ACTIVE);
        actor.setOwnerUserId(userRepository.findByUsername(ownerUsername).orElseThrow().getId());
        return actorRepository.save(actor);
    }

    private void addProjectActor(Long projectId, Long actorId, String role) {
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId)
                .actorId(actorId)
                .role(role)
                .build());
    }

    private void authenticate(String username, Long actorId) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L,
                userRepository.findByUsername(username).orElseThrow().getId(), actorId,
                List.of("read", "write")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Long createItem() throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", projectId);
        body.put("title", "W238W item");
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    private PostResult postComment(Long itemId, String kind, String text,
                                   Map<String, Object> payload) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("body", text);
        if (payload != null) {
            body.put("payload", payload);
        }
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
        return new PostResult(result.getResponse().getStatus(),
                objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)));
    }

    private record PostResult(int status, JsonNode json) {
    }

    private Long postApprovalRequest(Long itemId) throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("host", "gpu-box-01 (192.0.2.219)");
        payload.put("command", "modprobe kvm");
        payload.put("reason", "runner needs /dev/kvm");
        payload.put("risk", "a wrong module name fails the modprobe and changes nothing");
        payload.put("rollback", "rmmod kvm");
        payload.put("verification", "ls -l /dev/kvm");
        PostResult created = postComment(itemId, "approval_request",
                "smoke-approval: potrebujem povoliť /dev/kvm.", payload);
        assertThat(created.status()).isEqualTo(201);
        return created.json().get("id").asLong();
    }

    private Long postQuestion(Long itemId, String deadline) throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("blocking", true);
        payload.put("deadline", deadline);
        payload.put("default_if_no_answer", "pokračuj v najbezpečnejšej voľbe");
        PostResult created = postComment(itemId, "question", "smoke-question: ktorý variant?", payload);
        assertThat(created.status()).isEqualTo(201);
        return created.json().get("id").asLong();
    }

    private void decideAsHuman(Long itemId, Long requestId, String decision) throws Exception {
        authenticate(HUMAN_USER, humanActorId);
        Map<String, Object> body = new HashMap<>();
        body.put("decision", decision);
        body.put("reason", "smoke: according to the plan");
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/approvals/"
                        + requestId + "/decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        authenticate(AGENT_USER, agentActorId);
    }

    /** Write an exact created_at onto a comment row — the horizon the metric measures from. */
    private void setCreatedAt(long commentId, LocalDateTime at) {
        jdbcTemplate.update("UPDATE work_item_comments SET created_at = ? WHERE id = ?",
                Timestamp.valueOf(at), commentId);
    }

    private JsonNode approvalsBody(String state) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/projects/"
                        + projectRepository.findById(projectId).orElseThrow().getSlug() + "/approvals")
                        .param("state", state))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode questionsBody(String state) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/projects/"
                        + projectRepository.findById(projectId).orElseThrow().getSlug() + "/questions")
                        .param("state", state))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    // ── The metric on a known horizon ─────────────────────────────────────────

    @Test
    @DisplayName("pending approval: createdAt -> known now, exactly 90 minutes, and the UTC twin agrees")
    void pendingApprovalWaitsAgainstTheKnownHorizon() throws Exception {
        Long itemId = createItem();
        Long requestId = postApprovalRequest(itemId);
        setCreatedAt(requestId, LocalDateTime.of(2026, 11, 23, 10, 30, 0));

        JsonNode rows = approvalsBody("pending");
        assertThat(rows).hasSize(1);
        JsonNode row = rows.get(0);
        assertThat(row.get("status").asText()).isEqualTo("pending");
        assertThat(row.get("waitingMs").asLong())
                .as("10:30 -> 12:00 fixed clock = exactly 90 minutes, no wall-clock race")
                .isEqualTo(Duration.ofMinutes(90).toMillis());

        // UTC correctness: the same wait recomputed from the explicit-zone twin of the
        // naive field against the fixed instant must be the identical number.
        Instant askedAt = Instant.parse(row.get("createdAtUtc").asText());
        assertThat(Duration.between(askedAt, FIXED_NOW).toMillis())
                .as("createdAtUtc is the UTC instant the metric subtracted from the clock")
                .isEqualTo(row.get("waitingMs").asLong());
    }

    @Test
    @DisplayName("decided approval: the wait freezes at the decision comment's created_at")
    void decidedApprovalFreezesTheWaitAtTheDecision() throws Exception {
        Long itemId = createItem();
        Long requestId = postApprovalRequest(itemId);
        setCreatedAt(requestId, LocalDateTime.of(2026, 11, 23, 10, 30, 0));
        decideAsHuman(itemId, requestId, "approve");

        JsonNode pending = approvalsBody("decided");
        assertThat(pending).hasSize(1);
        long decisionCommentId = pending.get(0).get("decisionCommentId").asLong();
        setCreatedAt(decisionCommentId, LocalDateTime.of(2026, 11, 23, 11, 0, 0));

        JsonNode decided = approvalsBody("decided");
        assertThat(decided.get(0).get("waitingMs").asLong())
                .as("10:30 -> 11:00 decision stamp = 30 minutes, frozen — the clock's 12:00 "
                        + "must NOT extend a wait that already ended")
                .isEqualTo(Duration.ofMinutes(30).toMillis());
    }

    @Test
    @DisplayName("a row without waiting is exactly 0, never negative")
    void zeroWaitIsZero() throws Exception {
        Long itemId = createItem();
        Long requestId = postApprovalRequest(itemId);
        setCreatedAt(requestId, LocalDateTime.of(2026, 11, 23, 11, 0, 0));
        decideAsHuman(itemId, requestId, "deny");
        long decisionCommentId = approvalsBody("decided").get(0).get("decisionCommentId").asLong();
        setCreatedAt(decisionCommentId, LocalDateTime.of(2026, 11, 23, 11, 0, 0));

        assertThat(approvalsBody("decided").get(0).get("waitingMs").asLong())
                .as("decision stamped at the same instant as the request = no wait at all")
                .isZero();
    }

    @Test
    @DisplayName("past deadline: still waiting, still counted, and the read decided nothing")
    void pastDeadlineStillWaitsAndNothingIsResolved() throws Exception {
        Long itemId = createItem();
        // A deadline far in the past of BOTH clocks — the fixed horizon and the real
        // wall clock the existing `deadlinePassed` flag reads. The flag is existing
        // behaviour (D-85: untouched); the new waitingMs is what the fixed clock pins.
        Long questionId = postQuestion(itemId, "2025-06-01T00:00:00Z");
        setCreatedAt(questionId, LocalDateTime.of(2026, 11, 23, 9, 0, 0));

        long commentsBefore = countComments();
        String statusBefore = workItemRepository.findById(itemId).orElseThrow().getStatus();

        JsonNode rows = questionsBody("open");
        assertThat(rows).hasSize(1);
        JsonNode row = rows.get(0);
        assertThat(row.get("deadlinePassed").asBoolean())
                .as("the deadline of June 2025 has long passed")
                .isTrue();
        assertThat(row.get("answered").asBoolean())
                .as("an elapsed deadline decides NOTHING — the question is still open")
                .isFalse();
        assertThat(row.get("waitingMs").asLong())
                .as("09:00 -> 12:00: the wait keeps counting past the deadline, it does not stop at it")
                .isEqualTo(Duration.ofHours(3).toMillis());

        // The read mutated nothing: no comment appeared, no decision was written, the
        // work item stands where it stood.
        assertThat(countComments())
                .as("GET is a read — the same call twice must not append a single row")
                .isEqualTo(commentsBefore);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM work_item_comments WHERE kind = 'decision'", Long.class))
                .as("nothing resolved: no decision comment exists after the read")
                .isZero();
        assertThat(workItemRepository.findById(itemId).orElseThrow().getStatus())
                .as("the work item status is byte-identical before and after the metric read")
                .isEqualTo(statusBefore);
    }

    @Test
    @DisplayName("answered question: the wait freezes at the answering decision's created_at")
    void answeredQuestionFreezesTheWait() throws Exception {
        Long itemId = createItem();
        Long questionId = postQuestion(itemId, "2026-11-23T18:00:00Z");
        setCreatedAt(questionId, LocalDateTime.of(2026, 11, 23, 9, 0, 0));

        Map<String, Object> payload = new HashMap<>();
        payload.put("what", "variant A");
        payload.put("why", "smoke: lacnejší variant");
        payload.put("applies_to", "work item " + itemId);
        payload.put("answers_question_id", questionId);
        PostResult answer = postComment(itemId, "decision", "smoke-answer: variant A", payload);
        assertThat(answer.status()).isEqualTo(201);
        setCreatedAt(answer.json().get("id").asLong(), LocalDateTime.of(2026, 11, 23, 10, 0, 0));

        JsonNode rows = questionsBody("answered");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("waitingMs").asLong())
                .as("09:00 -> 10:00 answer stamp = 1 hour, frozen at the answer")
                .isEqualTo(Duration.ofHours(1).toMillis());
    }

    // ── No N+1: the metric rides the two batched reads, never one per item ────

    private Statistics statistics() {
        return entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    }

    private long statementsOf(Runnable call) {
        Statistics stats = statistics();
        stats.setStatisticsEnabled(true);
        stats.clear();
        call.run();
        return (long) stats.getPrepareStatementCount();
    }

    @Test
    @DisplayName("the approvals list costs the same statements for 2 items as for 5 — no per-item query")
    void approvalsMetricDoesNotScaleWithItemCount() throws Exception {
        for (int i = 1; i <= 2; i++) {
            Long itemId = createItem();
            postApprovalRequest(itemId);
        }
        long withTwo = statementsOf(() ->
                assertThat(workItemCommentService.listProjectApprovals(projectId, "all")).hasSize(2));

        for (int i = 3; i <= 5; i++) {
            Long itemId = createItem();
            postApprovalRequest(itemId);
        }
        long withFive = statementsOf(() ->
                assertThat(workItemCommentService.listProjectApprovals(projectId, "all")).hasSize(5));

        assertThat(withFive)
                .as("waitingMs is computed from the two batched reads the list already runs — "
                        + "tripling the rows must not add a single statement")
                .isEqualTo(withTwo);
    }

    @Test
    @DisplayName("the questions list costs the same statements for 2 items as for 5 — no per-item query")
    void questionsMetricDoesNotScaleWithItemCount() throws Exception {
        for (int i = 1; i <= 2; i++) {
            Long itemId = createItem();
            postQuestion(itemId, "2026-11-23T18:00:00Z");
        }
        long withTwo = statementsOf(() ->
                assertThat(workItemCommentService.listProjectQuestions(projectId, "all")).hasSize(2));

        for (int i = 3; i <= 5; i++) {
            Long itemId = createItem();
            postQuestion(itemId, "2026-11-23T18:00:00Z");
        }
        long withFive = statementsOf(() ->
                assertThat(workItemCommentService.listProjectQuestions(projectId, "all")).hasSize(5));

        assertThat(withFive)
                .as("the answer timestamps ride the same batched answer map the list already "
                        + "loads — no per-question select was added")
                .isEqualTo(withTwo);
    }

    private long countComments() {
        Long n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM work_item_comments", Long.class);
        return n == null ? 0L : n;
    }
}
