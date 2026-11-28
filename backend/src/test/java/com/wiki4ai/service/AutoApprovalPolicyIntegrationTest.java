package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.ProjectEscalationPolicy;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectEscalationPolicyRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemRepository;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The automatic decision policy of WIKI4AI-238, end to end: a project policy
 * ({@code auto_approval_policy}, V49) decides a matching {@code approval_request}
 * without a human, and the audit says so.
 *
 * <h2>What the card's acceptance pins here</h2>
 * <ul>
 *   <li><b>„Politika 'sandbox vždy povoliť' vyrieši žiadosť bez človeka a zapíše
 *   to.“</b> — the agent's 201 response already carries {@code approvalStatus:
 *   approved} and {@code approvalAutoResolved: true}; a {@code decision} comment
 *   exists, authored by the project's director, whose payload carries
 *   {@code auto_resolved: true} and {@code policy_rule} quoting the rule.</li>
 *   <li><b>the metric</b> — the register keeps M1's {@code waitingMs} (!130) on
 *   every row, and this MR adds {@code decidedAt} and {@code autoResolved} beside
 *   it.</li>
 *   <li><b>inert when it should be</b> — no policy, no matching rule, or no
 *   director to execute it all leave the request pending, byte-for-byte the
 *   pre-V49 behaviour (D-85).</li>
 *   <li><b>a malformed policy is a 400 at the write door</b>, never a policy that
 *   silently matches nothing.</li>
 * </ul>
 *
 * <h2>What is deliberately NOT relaxed</h2>
 * The WIKI4AI-240 human-decider door is untouched: a human can still decide an
 * undecided request, and deciding an already auto-resolved one is the idempotent
 * view, not a second audit row.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-238: auto approval policy decides matching requests")
class AutoApprovalPolicyIntegrationTest {

    private static final String AGENT_USER = "w238_agent_user";
    private static final String DIRECTOR_USER = "w238_director_user";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private WorkItemCommentRepository workItemCommentRepository;

    @Autowired
    private ProjectActorRepository projectActorRepository;

    @Autowired
    private ProjectPermissionRepository projectPermissionRepository;

    @Autowired
    private ProjectEscalationPolicyRepository escalationPolicyRepository;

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

    private Long agentActorId;
    private Long directorActorId;
    private Long projectId;
    private String projectSlug;

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(AGENT_USER, Role.USER);
        saveUser(DIRECTOR_USER, Role.USER);

        agentActorId = saveActor("w238-agent", AGENT_USER, Actor.KIND_AGENT).getId();
        directorActorId = saveActor("w238-director", DIRECTOR_USER, Actor.KIND_HUMAN).getId();

        projectId = projectService.createProject(
                ProjectCreateDTO.builder().name("W238 Auto Policy")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), AGENT_USER).getId();
        projectSlug = projectRepository.findById(projectId).orElseThrow().getSlug();
        addProjectActor(projectId, directorActorId, ProjectActor.ROLE_WORKER);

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
        jdbcTemplate.execute("DELETE FROM project_escalation_policy");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(AGENT_USER, DIRECTOR_USER)) {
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
        body.put("title", "W238 item");
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    /** The policy row written straight through the repository — the write door is tested separately. */
    private void setPolicy(String autoPolicy, Long director) {
        escalationPolicyRepository.save(ProjectEscalationPolicy.builder()
                .projectId(projectId)
                .directorActorId(director)
                .autoApprovalPolicy(autoPolicy)
                .build());
    }

    private Map<String, Object> approvalPayload(String command) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("host", "gpu-box-01 (192.0.2.219)");
        payload.put("command", command);
        payload.put("reason", "the agent needs this to continue");
        payload.put("risk", "a wrong command fails and changes nothing");
        payload.put("rollback", "undo exactly what the command did");
        payload.put("verification", "the follow-up smoke test passes");
        return payload;
    }

    private record PostResult(int status, JsonNode json) {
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

    private List<WorkItemComment> decisionComments(Long itemId) {
        return workItemCommentRepository
                .findByWorkItemIdOrderByCreatedAtAscIdAsc(itemId).stream()
                .filter(c -> WorkItemComment.KIND_DECISION.equals(c.getKind()))
                .toList();
    }

    // ── The acceptance of the card's policy half ──────────────────────────────

    @Nested
    @DisplayName("a matching policy decides without a human")
    class AutoResolve {

        @Test
        void theSandboxAlwaysAllowPolicyAnswersInTheCreatingCall() throws Exception {
            // the card's example, verbatim: "povolenia sandboxu vzdy povolit"
            setPolicy("allow:escalate sandbox*", directorActorId);
            Long itemId = createItem();

            PostResult created = postComment(itemId, "approval_request",
                    "Potrebujem escalate sandbox.",
                    approvalPayload("escalate sandbox to danger-full-access"));

            assertThat(created.status()).isEqualTo(201);
            assertThat(created.json().get("approvalStatus").asText()).isEqualTo("approved");
            assertThat(created.json().get("approvalAutoResolved").asBoolean()).isTrue();
            assertThat(created.json().has("decisionCommentId")).isTrue();
        }

        @Test
        void theDecisionCommentIsTheAuditAndNamesTheRule() throws Exception {
            setPolicy("allow:escalate sandbox*", directorActorId);
            Long itemId = createItem();
            postComment(itemId, "approval_request", "Escalácia.",
                    approvalPayload("escalate sandbox to danger-full-access"));

            List<WorkItemComment> decisions = decisionComments(itemId);
            assertThat(decisions).hasSize(1);
            WorkItemComment decision = decisions.get(0);
            assertThat(decision.getAuthorActorId()).isEqualTo(directorActorId);
            JsonNode payload = objectMapper.readTree(decision.getPayload());
            assertThat(payload.get(WorkItemCommentContract.APPROVAL_REQUEST_FIELD).asLong())
                    .isPositive();
            assertThat(payload.get(WorkItemCommentContract.APPROVAL_OUTCOME_FIELD).asText())
                    .isEqualTo("approved");
            assertThat(payload.get(AutoApprovalPolicyService.AUTO_RESOLVED_FIELD).asBoolean())
                    .isTrue();
            assertThat(payload.get(AutoApprovalPolicyService.POLICY_RULE_FIELD).asText())
                    .isEqualTo("allow:escalate sandbox*");
            // the decision contract's audit fields are present too — the register reads them
            assertThat(payload.get("why").asText()).contains("auto-resolved by project policy");
        }

        @Test
        void denyRuleDecidesDeniedAndFirstMatchWins() throws Exception {
            setPolicy("deny:rm *, allow:*", directorActorId);
            Long itemId = createItem();

            PostResult created = postComment(itemId, "approval_request", "Nebezpecna command.",
                    approvalPayload("rm -rf /var/cache"));
            assertThat(created.json().get("approvalStatus").asText()).isEqualTo("denied");
            assertThat(created.json().get("approvalAutoResolved").asBoolean()).isTrue();
        }

        @Test
        void aHumanDecisionAfterAnAutoOneIsTheIdempotentViewNotASecondAuditRow() throws Exception {
            setPolicy("allow:*", directorActorId);
            Long itemId = createItem();
            PostResult created = postComment(itemId, "approval_request", "Cokolvek.",
                    approvalPayload("git push"));
            long requestId = created.json().get("id").asLong();

            authenticate(DIRECTOR_USER, directorActorId);
            Map<String, Object> body = new HashMap<>();
            body.put("decision", "deny");
            body.put("reason", "trying to override the auto decision");
            MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId
                            + "/approvals/" + requestId + "/decision")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode view = objectMapper.readTree(
                    result.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(view.get("approvalStatus").asText()).isEqualTo("approved");
            assertThat(decisionComments(itemId)).hasSize(1);
        }
    }

    @Nested
    @DisplayName("the policy stays inert when it must")
    class Inert {

        @Test
        void noPolicyMeansPendingExactlyAsBeforeV49() throws Exception {
            Long itemId = createItem();
            PostResult created = postComment(itemId, "approval_request", "Escalácia.",
                    approvalPayload("escalate sandbox to danger-full-access"));
            // pending on a comment DTO means the field is absent (NON_NULL, D-85) —
            // exactly the shape a pre-V49 request had.
            assertThat(created.json().has("approvalStatus")).isFalse();
            assertThat(created.json().has("approvalAutoResolved")).isFalse();
            assertThat(decisionComments(itemId)).isEmpty();
        }

        @Test
        void aNonMatchingCommandStaysPending() throws Exception {
            setPolicy("allow:git push*", directorActorId);
            Long itemId = createItem();
            PostResult created = postComment(itemId, "approval_request", "Modprobe.",
                    approvalPayload("modprobe kvm"));
            assertThat(created.json().has("approvalStatus")).isFalse();
            assertThat(decisionComments(itemId)).isEmpty();
        }

        @Test
        void aPolicyWithoutADirectorToExecuteItStaysPending() throws Exception {
            setPolicy("allow:*", null);
            Long itemId = createItem();
            PostResult created = postComment(itemId, "approval_request", "Escalácia.",
                    approvalPayload("escalate sandbox"));
            assertThat(created.json().has("approvalStatus")).isFalse();
            assertThat(decisionComments(itemId)).isEmpty();
        }
    }

    // ── The write door: validate, never silently inert ────────────────────────

    @Nested
    @DisplayName("the escalation-policy door validates the policy")
    class WriteDoor {

        private org.springframework.test.web.servlet.ResultActions putPolicy(String autoApprovalPolicy) throws Exception {
            Map<String, Object> body = new HashMap<>();
            body.put("autoApprovalPolicy", autoApprovalPolicy);
            return mockMvc.perform(put("/api/v1/projects/" + projectId + "/escalation-policy")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(objectMapper.writeValueAsString(body)));
        }

        @Test
        void aValidPolicyRoundTripsThroughGet() throws Exception {
            MvcResult result = putPolicy("allow:escalate sandbox*, deny:rm *")
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode json = objectMapper.readTree(
                    result.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(json.get("autoApprovalPolicy").asText())
                    .isEqualTo("allow:escalate sandbox*, deny:rm *");

            MvcResult got = mockMvc.perform(get("/api/v1/projects/" + projectId
                            + "/escalation-policy"))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(objectMapper.readTree(
                            got.getResponse().getContentAsString(StandardCharsets.UTF_8))
                            .get("autoApprovalPolicy").asText())
                    .isEqualTo("allow:escalate sandbox*, deny:rm *");
        }

        @Test
        void aMalformedRuleIsA400NamingTheFieldAndTheToken() throws Exception {
            MvcResult result = putPolicy("always allow sandbox")
                    .andExpect(status().isBadRequest())
                    .andReturn();
            String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).contains("autoApprovalPolicy");
            assertThat(body).contains("always allow sandbox");
            // and the stored policy is untouched — a refused write never half-applies
            assertThat(escalationPolicyRepository.findById(projectId)
                    .map(ProjectEscalationPolicy::getAutoApprovalPolicy).orElse(null)).isNull();
        }

        @Test
        void anEmptyStringClearsThePolicyBackToNull() throws Exception {
            putPolicy("allow:*").andExpect(status().isOk());
            putPolicy("").andExpect(status().isOk());
            assertThat(escalationPolicyRepository.findById(projectId)
                    .orElseThrow().getAutoApprovalPolicy()).isNull();
        }
    }

    // ── The metric: how long an agent waited ──────────────────────────────────

    @Nested
    @DisplayName("the approvals register carries the waiting metric")
    class Metric {

        @Test
        void decidedRowsCarryDecidedAtWaitedMsAndTheAutoMarker() throws Exception {
            setPolicy("allow:escalate sandbox*", directorActorId);
            Long itemId = createItem();
            postComment(itemId, "approval_request", "Escalácia.",
                    approvalPayload("escalate sandbox to danger-full-access"));

            MvcResult result = mockMvc.perform(get("/api/v1/projects/" + projectSlug
                            + "/approvals?state=all"))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode rows = objectMapper.readTree(
                    result.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(rows).hasSize(1);
            JsonNode row = rows.get(0);
            assertThat(row.get("status").asText()).isEqualTo("approved");
            assertThat(row.get("autoResolved").asBoolean()).isTrue();
            assertThat(row.get("decidedAt").isNull()).isFalse();
            assertThat(row.get("decidedAtUtc").isNull()).isFalse();
            assertThat(row.get("waitingMs").asLong()).isGreaterThanOrEqualTo(0L);
        }

        @Test
        void pendingRowsWaitTooAndReadAutoResolvedFalse() throws Exception {
            setPolicy("allow:git push*", directorActorId);
            Long itemId = createItem();
            postComment(itemId, "approval_request", "Modprobe.", approvalPayload("modprobe kvm"));

            MvcResult result = mockMvc.perform(get("/api/v1/projects/" + projectSlug
                            + "/approvals?state=pending"))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode rows = objectMapper.readTree(
                    result.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(rows).hasSize(1);
            JsonNode row = rows.get(0);
            assertThat(row.get("status").asText()).isEqualTo("pending");
            assertThat(row.get("waitingMs").asLong()).isGreaterThanOrEqualTo(0L);
            assertThat(row.get("decidedAt").isNull()).isTrue();
            assertThat(row.get("autoResolved").asBoolean()).isFalse();
        }

        @Test
        void aHumanDecisionReadsAutoResolvedFalse() throws Exception {
            Long itemId = createItem();
            PostResult created = postComment(itemId, "approval_request", "Escalácia.",
                    approvalPayload("escalate sandbox"));
            long requestId = created.json().get("id").asLong();

            authenticate(DIRECTOR_USER, directorActorId);
            Map<String, Object> body = new HashMap<>();
            body.put("decision", "approve");
            body.put("reason", "human yes");
            mockMvc.perform(post("/api/v1/work-items/" + itemId + "/approvals/" + requestId
                            + "/decision")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isOk());

            MvcResult result = mockMvc.perform(get("/api/v1/projects/" + projectSlug
                            + "/approvals?state=decided"))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode rows = objectMapper.readTree(
                    result.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0).get("autoResolved").asBoolean()).isFalse();
            assertThat(rows.get(0).get("decidedByActorId").asLong()).isEqualTo(directorActorId);
        }
    }
}
