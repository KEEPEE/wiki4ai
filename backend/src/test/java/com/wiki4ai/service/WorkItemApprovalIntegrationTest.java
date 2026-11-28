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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for WIKI4AI-240: a structured request for a host change
 * ({@code kind=approval_request}) and the Approve/Deny decision that answers it —
 * against the real H2 database, the real {@link WorkItemCommentService}, the real
 * {@link com.wiki4ai.controller.WorkItemCommentController}, the real
 * {@link com.wiki4ai.controller.WorkItemApprovalController}, the real decision
 * register (WIKI4AI-229) and the real {@link ActorInboxService}.
 *
 * <h2>The design these tests pin down</h2>
 * The request is an ordinary append-only comment with a six-field contract. The
 * decision is <b>another</b> comment — an append-only {@code decision} carrying the
 * payload keys {@code approval_request_comment_id} and {@code approval_outcome}, the
 * same convention as 243/217/229 — and the read derives {@code approvalStatus} /
 * {@code decisionCommentId} / {@code decisionReason} on the request. No comment row
 * is ever updated, and no migration exists: the schema of V22 is untouched.
 *
 * <h2>The card's acceptance</h2>
 * <ul>
 *   <li><b>audit, kto a kedy schválil</b> — the decision comment names its author
 *   (a human actor) and its {@code created_at}; the request points at it through
 *   {@code decisionCommentId}.</li>
 *   <li><b>viditeľné v registri rozhodnutí (WIKI4AI-229)</b> — the decision appears
 *   in {@code GET .../decisions} with {@code decisionStatus=current}.</li>
 *   <li><b>rozhodnutie do inboxu agentu</b> — the decision comment rides the existing
 *   {@code comment} stream of the requester's inbox; the inbox itself did not change.</li>
 * </ul>
 *
 * <h2>The security core of the card</h2>
 * An agent cannot decide — only a {@code kind='human'} actor can; the author of the
 * request cannot decide it; the decision payload keys are not caller-writable through
 * {@code POST .../comments}. Every one of those refusals is asserted below.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-240: approval_request comment with Approve/Deny decision")
class WorkItemApprovalIntegrationTest {

    private static final String AGENT_USER = "w240_agent_user";
    private static final String HUMAN_USER = "w240_human_user";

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
    private Long humanActorId;
    private Long projectId;

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(AGENT_USER, Role.USER);
        saveUser(HUMAN_USER, Role.USER);

        agentActorId = saveActor("w240-agent", AGENT_USER, Actor.KIND_AGENT).getId();
        humanActorId = saveActor("w240-director", HUMAN_USER, Actor.KIND_HUMAN).getId();

        projectId = projectService.createProject(
                ProjectCreateDTO.builder().name("W240 Public")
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
        body.put("title", "W240 item");
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    /** The card's example request: /dev/kvm on the runner host, vault-referenced credential. */
    private Map<String, Object> approvalPayload() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("host", "gpu-box-01 (192.0.2.219)");
        payload.put("command", "modprobe kvm && modprobe kvm_amd (credential: vault entry 74)");
        payload.put("reason", "runner needs /dev/kvm for the emulator job");
        payload.put("risk", "a wrong module name fails the modprobe and changes nothing");
        payload.put("rollback", "rmmod kvm_amd; revert the udev rule the command adds");
        payload.put("verification", "ls -l /dev/kvm exists; emulator smoke test passes");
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

    private Long postApprovalRequest(Long itemId) throws Exception {
        PostResult created = postComment(itemId, "approval_request",
                "Potrebujem povoliť /dev/kvm na runneri.", approvalPayload());
        assertThat(created.status()).isEqualTo(201);
        return created.json().get("id").asLong();
    }

    private PostResult decide(Long itemId, Long requestId, Map<String, Object> body) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/approvals/"
                        + requestId + "/decision")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
        return new PostResult(result.getResponse().getStatus(),
                objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)));
    }

    private JsonNode commentNode(Long itemId, Long commentId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode content = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("content");
        for (JsonNode node : content) {
            if (node.get("id").asLong() == commentId) {
                return node;
            }
        }
        return null;
    }

    private JsonNode decisions(Long itemId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/decisions"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode inbox(Long actorId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + actorId + "/inbox"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private boolean inboxHasComment(JsonNode inboxPage, long commentId) {
        for (JsonNode item : inboxPage.get("items")) {
            String stream = item.get("stream").asText();
            if (("comment".equals(stream) || "mention".equals(stream))
                    && item.get("id").asLong() == commentId) {
                return true;
            }
        }
        return false;
    }

    // ── AC of the card ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC of the card")
    class Acceptance {

        @Test
        @DisplayName("a structured request is accepted and reads back pending")
        void structuredRequestIsAcceptedAndPending() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);

            JsonNode request = commentNode(itemId, requestId);
            assertThat(request).isNotNull();
            assertThat(request.get("kind").asText()).isEqualTo("approval_request");
            assertThat(request.get("approvalStatus").asText())
                    .as("the card: the item is handled as waiting while nobody decided")
                    .isEqualTo("pending");
            for (String field : List.of("host", "command", "reason", "risk", "rollback", "verification")) {
                assertThat(request.get("payload").has(field))
                        .as("the card names '%s' as a field of the request", field)
                        .isTrue();
            }
        }

        @Test
        @DisplayName("approve: audit who decided and when, visible in the decision register")
        void approveIsAuditedAndVisibleInTheRegister() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);

            authenticate(HUMAN_USER, humanActorId);
            PostResult view = decide(itemId, requestId,
                    Map.of("decision", "approve", "reason", "kvm je potrebné, rollback je bezpečný"));
            assertThat(view.status()).isEqualTo(200);
            assertThat(view.json().get("approvalStatus").asText()).isEqualTo("approved");
            long decisionId = view.json().get("decisionCommentId").asLong();

            // The audit: the decision comment names a human author and a timestamp.
            JsonNode decision = commentNode(itemId, decisionId);
            assertThat(decision).isNotNull();
            assertThat(decision.get("kind").asText()).isEqualTo("decision");
            assertThat(decision.get("authorActorId").asLong())
                    .as("audit: WHO approved")
                    .isEqualTo(humanActorId);
            assertThat(decision.get("createdAt").isNull()).isFalse(); // audit: WHEN
            assertThat(decision.get("payload").get("approval_request_comment_id").asLong())
                    .isEqualTo(requestId);
            assertThat(decision.get("payload").get("approval_outcome").asText()).isEqualTo("approved");

            // The register of WIKI4AI-229: the card's „viditeľné v registri rozhodnutí“.
            JsonNode register = decisions(itemId);
            boolean inRegister = false;
            for (JsonNode node : register.get("content")) {
                if (node.get("id").asLong() == decisionId) {
                    inRegister = true;
                    assertThat(node.get("decisionStatus").asText()).isEqualTo("current");
                }
            }
            assertThat(inRegister)
                    .as("the card: 'viditeľné v registri rozhodnutí (WIKI4AI-229)'")
                    .isTrue();

            // The request now points at its decision and carries its reason.
            JsonNode request = commentNode(itemId, requestId);
            assertThat(request.get("approvalStatus").asText()).isEqualTo("approved");
            assertThat(request.get("decisionCommentId").asLong()).isEqualTo(decisionId);
            assertThat(request.get("decisionReason").asText()).contains("rollback je bezpečný");
        }

        @Test
        @DisplayName("deny: the request reads denied and the decision is in the register too")
        void denyIsRecorded() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);

            authenticate(HUMAN_USER, humanActorId);
            PostResult view = decide(itemId, requestId,
                    Map.of("decision", "deny", "reason", "emulátor na tomto hostovi nepotrebujeme"));
            assertThat(view.status()).isEqualTo(200);
            assertThat(view.json().get("approvalStatus").asText()).isEqualTo("denied");

            JsonNode request = commentNode(itemId, requestId);
            assertThat(request.get("approvalStatus").asText()).isEqualTo("denied");
            long decisionId = request.get("decisionCommentId").asLong();
            JsonNode decision = commentNode(itemId, decisionId);
            assertThat(decision.get("payload").get("approval_outcome").asText()).isEqualTo("denied");
        }

        @Test
        @DisplayName("the decision reaches the requesting agent's inbox through the existing comment stream")
        void decisionReachesTheAgentInbox() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);

            authenticate(HUMAN_USER, humanActorId);
            PostResult view = decide(itemId, requestId,
                    Map.of("decision", "approve", "reason", "ok"));
            long decisionId = view.json().get("decisionCommentId").asLong();

            authenticate(AGENT_USER, agentActorId);
            assertThat(inboxHasComment(inbox(agentActorId), decisionId))
                    .as("the card: 'Agent dostane rozhodnutie do inboxu' — no inbox change (D-85)")
                    .isTrue();
        }
    }

    // ── Security: who may decide ──────────────────────────────────────────────

    @Nested
    @DisplayName("security: an agent never decides its own host change")
    class Security {

        @Test
        @DisplayName("an agent credential deciding is 403")
        void agentCannotDecide() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);

            // The agent who wrote the request tries to approve it — still authenticated
            // as the agent (kind='agent').
            PostResult view = decide(itemId, requestId, Map.of("decision", "approve", "reason", "self"));
            assertThat(view.status()).isEqualTo(403);
            assertThat(view.json().get("message").asText()).contains("human");
        }

        @Test
        @DisplayName("a human actor who authored the request cannot decide it")
        void authorCannotDecideOwnRequest() throws Exception {
            Long itemId = createItem();
            authenticate(HUMAN_USER, humanActorId);
            Long requestId = postApprovalRequest(itemId);

            PostResult view = decide(itemId, requestId, Map.of("decision", "approve", "reason", "self"));
            assertThat(view.status()).isEqualTo(403);
            assertThat(view.json().get("message").asText()).contains("authored");
        }

        @Test
        @DisplayName("the decision payload keys are not caller-writable through POST comments (422)")
        void decisionKeysAreNotCallerWritable() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);

            Map<String, Object> smuggled = new HashMap<>();
            smuggled.put("what", "self-approved");
            smuggled.put("why", "no reason");
            smuggled.put("applies_to", "my request");
            smuggled.put("approval_request_comment_id", requestId);
            smuggled.put("approval_outcome", "approved");
            PostResult view = postComment(itemId, "decision", "self-approved", smuggled);
            assertThat(view.status()).isEqualTo(422);
            assertThat(view.json().get("message").asText())
                    .contains("approval_request_comment_id");
        }

        @Test
        @DisplayName("a decision naming a non-request target is 404; a missing reason is 400")
        void badTargetIs404AndMissingReasonIs400() throws Exception {
            Long itemId = createItem();
            Long noteId = postComment(itemId, "note", "not a request", null).json().get("id").asLong();

            authenticate(HUMAN_USER, humanActorId);
            assertThat(decide(itemId, noteId, Map.of("decision", "approve", "reason", "x")).status())
                    .isEqualTo(404);
            assertThat(decide(itemId, 999999L, Map.of("decision", "approve", "reason", "x")).status())
                    .isEqualTo(404);

            Long requestId = postApprovalRequest(itemId);
            PostResult noReason = decide(itemId, requestId, Map.of("decision", "approve"));
            assertThat(noReason.status()).isEqualTo(400);
            PostResult badDecision = decide(itemId, requestId,
                    Map.of("decision", "maybe", "reason", "x"));
            assertThat(badDecision.status()).isEqualTo(400);
        }
    }

    // ── Idempotency and audit integrity ───────────────────────────────────────

    @Nested
    @DisplayName("idempotency and audit")
    class Audit {

        @Test
        @DisplayName("a second decision writes no second audit row and returns the current view")
        void secondDecisionIsIdempotent() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);

            authenticate(HUMAN_USER, humanActorId);
            PostResult first = decide(itemId, requestId,
                    Map.of("decision", "approve", "reason", "first answer"));
            long decisionId = first.json().get("decisionCommentId").asLong();

            PostResult second = decide(itemId, requestId,
                    Map.of("decision", "deny", "reason", "changed my mind"));
            assertThat(second.status()).isEqualTo(200);
            assertThat(second.json().get("approvalStatus").asText())
                    .as("the first decision stands; changing it is a supersede through the register")
                    .isEqualTo("approved");
            assertThat(second.json().get("decisionCommentId").asLong()).isEqualTo(decisionId);

            long decisionRows = workItemCommentRepository
                    .findByWorkItemIdOrderByCreatedAtAscIdAsc(itemId).stream()
                    .filter(c -> "decision".equals(c.getKind()))
                    .count();
            assertThat(decisionRows)
                    .as("a retry is not a second statement — the audit stays unambiguous")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("the request row is never rewritten: its body and payload survive the decision")
        void requestKeepsItsOriginalText() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);
            String originalBody = commentNode(itemId, requestId).get("body").asText();

            authenticate(HUMAN_USER, humanActorId);
            decide(itemId, requestId, Map.of("decision", "deny", "reason", "no"));

            JsonNode request = commentNode(itemId, requestId);
            assertThat(request.get("body").asText()).isEqualTo(originalBody);
            assertThat(request.get("payload").get("command").asText())
                    .contains("modprobe kvm");
        }
    }

    // ── Backward compatibility (D-85) ─────────────────────────────────────────

    @Nested
    @DisplayName("backward compatibility (D-85)")
    class BackwardCompatibility {

        @Test
        @DisplayName("comments of other kinds carry none of the three approval fields")
        void otherKindsCarryNoApprovalFields() throws Exception {
            Long itemId = createItem();
            Long noteId = postComment(itemId, "note", "plain note", null).json().get("id").asLong();
            Long decisionId = postComment(itemId, "decision", "plain decision",
                    Map.of("what", "x", "why", "y", "applies_to", "z")).json().get("id").asLong();

            assertThat(commentNode(itemId, noteId).has("approvalStatus")).isFalse();
            assertThat(commentNode(itemId, decisionId).has("approvalStatus")).isFalse();
            assertThat(commentNode(itemId, decisionId).has("decisionCommentId")).isFalse();
        }

        @Test
        @DisplayName("an approval_request missing a required field is 422, not a silent store")
        void incompleteRequestIsRejected() throws Exception {
            Long itemId = createItem();
            Map<String, Object> payload = approvalPayload();
            payload.remove("rollback");
            PostResult view = postComment(itemId, "approval_request", "no rollback named", payload);
            assertThat(view.status()).isEqualTo(422);
            assertThat(view.json().get("message").asText()).contains("rollback");
        }
    }

    /**
     * WIKI4AI-238: the project-level "awaiting decision" view of approvals — the sibling
     * of the questions list of WIKI4AI-246. The card's acceptance is that a waiting agent
     * is visible as an awaiting decision in one call; this is that call for approvals.
     */
    @Nested
    @DisplayName("WIKI4AI-238: GET /projects/{slug}/approvals — čaká na rozhodnutie")
    class ProjectApprovalsView {

        @Test
        @DisplayName("a fresh request reads pending with the six contract fields, so the decider decides from the row alone")
        void pendingRequestIsAwaitingDecision() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);

            JsonNode rows = approvals("pending");

            assertThat(rows).hasSize(1);
            JsonNode row = rows.get(0);
            assertThat(row.get("id").asLong()).isEqualTo(requestId);
            assertThat(row.get("workItemId").asLong()).isEqualTo(itemId);
            assertThat(row.get("status").asText())
                    .as("the card's 'čaká na rozhodnutie' state, spelled the way 240 spells it")
                    .isEqualTo("pending");
            assertThat(row.get("host").asText()).isEqualTo("gpu-box-01 (192.0.2.219)");
            assertThat(row.get("command").asText()).contains("modprobe kvm");
            assertThat(row.get("rollback").asText()).contains("rmmod");
            assertThat(row.get("verification").asText()).contains("/dev/kvm");
            assertThat(row.get("decisionCommentId").isNull())
                    .as("no audit yet — the sibling ProjectQuestionDTO spells the same absence null")
                    .isTrue();
            assertThat(row.get("createdAtUtc").asText())
                    .as("a reader timing how long an agent waited needs a zone (WIKI4AI-221)")
                    .endsWith("Z");
        }

        @Test
        @DisplayName("the decision moves the row out of pending and into decided, carrying the audit")
        void decidedRequestLeavesPendingAndCarriesTheAudit() throws Exception {
            Long itemId = createItem();
            Long requestId = postApprovalRequest(itemId);
            authenticate(HUMAN_USER, humanActorId);
            PostResult decision = decide(itemId, requestId,
                    Map.of("decision", "approve", "reason", "kvm povolené, over emulátorom"));
            assertThat(decision.status()).isEqualTo(200);
            Long decisionCommentId = decision.json().get("decisionCommentId").asLong();

            assertThat(approvals("pending")).isEmpty();

            JsonNode decided = approvals("decided");
            assertThat(decided).hasSize(1);
            assertThat(decided.get(0).get("status").asText()).isEqualTo("approved");
            assertThat(decided.get(0).get("decisionCommentId").asLong()).isEqualTo(decisionCommentId);
            assertThat(decided.get(0).get("decisionReason").asText()).contains("kvm povolené");
            assertThat(decided.get(0).get("decidedByActorId").asLong()).isEqualTo(humanActorId);

            assertThat(approvals("all")).hasSize(1);
        }

        @Test
        @DisplayName("a typo in the state filter is a 400 naming the three, never a silent everything")
        void unknownStateIsRefused() throws Exception {
            MvcResult result = mockMvc.perform(get("/api/v1/projects/" + projectSlug() + "/approvals")
                            .param("state", "everyting"))
                    .andExpect(status().isBadRequest())
                    .andReturn();
            String message = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            for (String word : List.of("pending", "decided", "all")) {
                assertThat(message).contains(word);
            }
        }

        private JsonNode approvals(String state) throws Exception {
            MvcResult result = mockMvc.perform(get("/api/v1/projects/" + projectSlug() + "/approvals")
                            .param("state", state))
                    .andExpect(status().isOk())
                    .andReturn();
            return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        }

        private String projectSlug() {
            return projectRepository.findById(projectId).orElseThrow().getSlug();
        }
    }
}
