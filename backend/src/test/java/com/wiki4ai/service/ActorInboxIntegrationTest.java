package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.InboxItemDTO;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.UnseenEventsDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.ProjectEscalationPolicy;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectEscalationPolicyRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
import com.wiki4ai.repository.WorkItemRepository;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-152 and WIKI4AI-153: the four streams of an actor's inbox, who may read it, the
 * limit of a page, and the marker that says what the actor has seen.
 *
 * <h2>What this class is not</h2>
 * It is not the cursor test. The cursor is the decision of WIKI4AI-152 and it lives in
 * {@code ActorInboxCursorIntegrationTest}, so that "two reads with the same cursor return
 * nothing" fails with a message that says exactly that.
 *
 * <h2>Rule 5b</h2>
 * {@link #cleanState()} runs in {@code @BeforeEach} AND {@code @AfterEach}, children before
 * parents: {@code work_item_comments → work_item_events → work_items → project_actors →
 * project_permissions → api_tokens → actors → projects → users}. Comments and events are
 * removed with a native {@code DELETE} because both repositories refuse {@code deleteAll()}
 * — {@code WorkItemCommentRepository} since WIKI4AI-148, {@code WorkItemEventRepository}
 * since WIKI4AI-172 — and a test fixture is allowed to do what the domain forbids, as long
 * as it says so in the SQL it runs. No {@code @DirtiesContext} anywhere: it is what broke
 * 59 tests once already.
 *
 * <h2>Why Hibernate statistics are on for this class</h2>
 * AC 154 asks for a proof that an inbox read does not fan out into one query per item, and
 * the only honest counter is Hibernate's own. It is enabled as a property of this class,
 * which gives this class its own cached context; nothing else is touched and nothing is
 * dirtied.
 */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-152+153: inbox streams, access, limit, ordering, and the unseen marker")
class ActorInboxIntegrationTest {

    private static final String OWNER = "wi152_owner";
    private static final String STRANGER = "wi152_stranger";
    private static final String ADMIN = "wi152_admin";

    private static final String AGENT_HANDLE = "wi152-agent";
    private static final String STRANGER_HANDLE = "wi152-stranger-agent";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ActorInboxService actorInboxService;

    @Autowired
    private WorkItemLeaseReaper workItemLeaseReaper;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private WorkItemCommentRepository workItemCommentRepository;

    @Autowired
    private WorkItemEventRepository workItemEventRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectActorRepository projectActorRepository;

    @Autowired
    private ProjectPermissionRepository projectPermissionRepository;

    /** WIKI4AI-246: the policy row is the only fixture the escalation stream needs. */
    @Autowired
    private ProjectEscalationPolicyRepository projectEscalationPolicyRepository;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private ApiTokenRepository apiTokenRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    private Long agentActorId;
    private Long strangerActorId;
    private Long publicProjectId;
    private Long strangerProjectId;

    private Statistics statistics;

    // ── Rule 5b ───────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveUser(ADMIN, Role.ADMIN);

        agentActorId = saveActor(AGENT_HANDLE, OWNER).getId();
        strangerActorId = saveActor(STRANGER_HANDLE, STRANGER).getId();

        publicProjectId = createProject("WI152 Public", Project.VISIBILITY_PUBLIC, OWNER);
        strangerProjectId = createProject("WI152 Stranger", Project.VISIBILITY_PRIVATE, STRANGER);

        // Both agents are members of the public project. That is not incidental: the mention
        // stream is scoped to the projects its actor belongs to, because a comment in a
        // project the actor has no role in is a comment the actor may not read (403 on
        // GET /work-items/{id}/comments), and the inbox must not show what the item refuses.
        addProjectActor(publicProjectId, agentActorId, ProjectActor.ROLE_WORKER);
        addProjectActor(publicProjectId, strangerActorId, ProjectActor.ROLE_WORKER);

        authenticate(OWNER, agentActorId);

        statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** work_item_comments → work_item_events → work_items → project_actors → project_permissions → api_tokens → actors → projects → users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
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
        actor.setStatus(Actor.STATUS_ACTIVE);
        actor.setOwnerUserId(userIdOf(ownerUsername));
        return actorRepository.save(actor);
    }

    private Long createProject(String name, String visibility, String username) {
        return projectService.createProject(
                ProjectCreateDTO.builder().name(name).visibility(visibility).build(), username).getId();
    }

    private void addProjectActor(Long projectId, Long actorId, String role) {
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId)
                .actorId(actorId)
                .role(role)
                .build());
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

    /**
     * WIKI4AI-141: a human session — authenticated, no {@code ApiTokenAuthenticationDetails}.
     * The ADMIN-role branch of the visibility/access rule rides this path only; an
     * ADMIN-owned token without the {@code admin} scope no longer inherits it.
     */
    private void authenticateSession(String username) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(null);
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Long createItem(String title, Long projectId) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", projectId);
        body.put("title", title);
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    /**
     * Create an item and claim it. The claim is two calls because a created item lands in
     * 'backlog' ({@link com.wiki4ai.model.WorkItem#DEFAULT_STATUS}) and 'claimed' is only
     * reachable from 'ready' — which is also why the claim is not a status a create may set.
     */
    private Long createClaimedItem(String title, Long projectId) throws Exception {
        Long id = createItem(title, projectId);
        transitionItem(id, "ready");
        claimItem(id);
        return id;
    }

    private void claimItem(Long id) throws Exception {
        mockMvc.perform(post("/api/v1/work-items/" + id + "/claim"))
                .andExpect(status().isOk());
    }

    private void transitionItem(Long id, String statusValue) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("status", statusValue);
        mockMvc.perform(put("/api/v1/work-items/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk());
    }

    private void postComment(Long itemId, String kind, String text, Map<String, Object> payload)
            throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("body", text);
        if (payload != null) {
            body.put("payload", payload);
        }
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated());
    }

    private JsonNode readInbox(String query) throws Exception {
        return readInbox(agentActorId, query);
    }

    private JsonNode readInbox(Long actorId, String query) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + actorId + "/inbox" + query))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    /** The items of one stream, in the order the response carried them. */
    private List<JsonNode> streamOf(JsonNode inbox, String stream) {
        List<JsonNode> items = new ArrayList<>();
        inbox.get("items").forEach(node -> {
            if (stream.equals(node.get("stream").asText())) {
                items.add(node);
            }
        });
        return items;
    }

    private List<String> bodiesOf(List<JsonNode> items) {
        List<String> bodies = new ArrayList<>();
        items.forEach(node -> bodies.add(node.get("body").asText()));
        return bodies;
    }

    private List<Long> idsOf(List<JsonNode> items) {
        List<Long> ids = new ArrayList<>();
        items.forEach(node -> ids.add(node.get("id").asLong()));
        return ids;
    }

    // ── AC 152: stream 1 ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC 152: items assigned to me")
    class AssignedItems {

        @Test
        @DisplayName("an item I claimed is in the 'item' stream")
        void claimedItemIsInMyInbox() throws Exception {
            Long id = createClaimedItem("WI152 claimed", publicProjectId);

            List<JsonNode> items = streamOf(readInbox(""), "item");

            assertThat(idsOf(items)).containsExactly(id);
            assertThat(items.get(0).get("workItemId").asLong()).isEqualTo(id);
            assertThat(items.get(0).get("title").asText()).isEqualTo("WI152 claimed");
            assertThat(items.get(0).get("kind").asText()).isEqualTo("claimed");
        }

        @Test
        @DisplayName("an item assigned to another actor is not in my inbox")
        void anotherActorsItemIsAbsent() throws Exception {
            authenticate(STRANGER, strangerActorId);
            Long theirs = createClaimedItem("WI152 theirs", publicProjectId);
            authenticate(OWNER, agentActorId);

            assertThat(streamOf(readInbox(""), "item")).isEmpty();
        }

        @Test
        @DisplayName("an item in a project I am not a member of is not in my inbox")
        void foreignProjectItemIsAbsent() throws Exception {
            authenticate(STRANGER, strangerActorId);
            Long foreign = createClaimedItem("WI152 foreign project", strangerProjectId);
            authenticate(OWNER, agentActorId);

            assertThat(streamOf(readInbox(""), "item")).isEmpty();
        }
    }

    // ── AC 152: stream 2 ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC 152: comments on the items I created or hold")
    class CommentsOnMyItems {

        @Test
        @DisplayName("a comment on my item is in the 'comment' stream, whoever wrote it")
        void commentOnMyItemIsInMyInbox() throws Exception {
            Long id = createItem("WI152 commented", publicProjectId);
            postComment(id, "note", "a note from me", null);

            authenticate(STRANGER, strangerActorId);
            postComment(id, "blocker", "blocked by something",
                    Map.of("blocking", "something", "needs_human", true));
            authenticate(OWNER, agentActorId);

            List<JsonNode> comments = streamOf(readInbox(""), "comment");

            assertThat(bodiesOf(comments))
                    .as("mine and somebody else's, both on my item, oldest first")
                    .containsExactly("a note from me", "blocked by something");
            assertThat(comments).allSatisfy(node ->
                    assertThat(node.get("workItemId").asLong()).isEqualTo(id));
        }

        @Test
        @DisplayName("a comment on an item I neither created nor hold is not in my inbox")
        void commentOnForeignItemIsAbsent() throws Exception {
            authenticate(STRANGER, strangerActorId);
            Long theirs = createItem("WI152 theirs", publicProjectId);
            postComment(theirs, "note", "not addressed to anybody", null);
            authenticate(OWNER, agentActorId);

            assertThat(streamOf(readInbox(""), "comment")).isEmpty();
        }

        @Test
        @DisplayName("the payload of a comment comes back decoded, not as TEXT")
        void payloadIsDecoded() throws Exception {
            Long id = createItem("WI152 payload", publicProjectId);
            postComment(id, "decision", "we keep the cursor per stream",
                    Map.of("what", "per-stream cursor", "why", "four id sequences",
                            "applies_to", "inbox"));

            JsonNode comment = streamOf(readInbox(""), "comment").get(0);

            assertThat(comment.get("payload").get("what").asText()).isEqualTo("per-stream cursor");
            assertThat(comment.get("payload").get("applies_to").asText()).isEqualTo("inbox");
        }
    }

    // ── AC 152: stream 3 ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC 152: mentions are handoffs addressed to my handle")
    class Mentions {

        @Test
        @DisplayName("a handoff to my handle is a mention — no new feature was invented for it")
        void handoffToMyHandleIsAMention() throws Exception {
            // Written by the other agent, on the other agent's item, in a project both belong
            // to. That is what a handoff is: work passed on. The row is a
            // work_item_comments row of kind 'handoff' — the same row WIKI4AI-148 stores.
            authenticate(STRANGER, strangerActorId);
            Long id = createItem("WI152 handed to me", publicProjectId);
            postComment(id, "handoff", "please take this one", Map.of("to_handle", AGENT_HANDLE, "context", "the item is ready for the next step"));
            authenticate(OWNER, agentActorId);

            List<JsonNode> mentions = streamOf(readInbox(""), "mention");

            assertThat(bodiesOf(mentions)).containsExactly("please take this one");
            assertThat(mentions.get(0).get("kind").asText()).isEqualTo("handoff");
            assertThat(mentions.get(0).get("payload").get("to_handle").asText()).isEqualTo(AGENT_HANDLE);
            assertThat(mentions.get(0).get("workItemId").asLong()).isEqualTo(id);
        }

        @Test
        @DisplayName("a handoff to another actor is not my mention")
        void handoffToAnotherHandleIsAbsent() throws Exception {
            authenticate(STRANGER, strangerActorId);
            Long id = createItem("WI152 handed elsewhere", publicProjectId);
            postComment(id, "handoff", "not for you", Map.of("to_handle", STRANGER_HANDLE, "context", "the item is ready for the next step"));
            authenticate(OWNER, agentActorId);

            JsonNode inbox = readInbox("");
            assertThat(streamOf(inbox, "mention")).isEmpty();
            // And it is not smuggled in through the comment stream: the item is not mine.
            assertThat(streamOf(inbox, "comment")).isEmpty();
        }

        @Test
        @DisplayName("to_handle written in upper case still matches: handles are normalized")
        void handoffHandleIsNormalized() throws Exception {
            authenticate(STRANGER, strangerActorId);
            Long id = createItem("WI152 shouted handoff", publicProjectId);
            // The write path validates the handle case-insensitively but stores the payload
            // as it was given, so the stored value here is upper case on purpose.
            postComment(id, "handoff", "shouted at me", Map.of("to_handle", "WI152-AGENT", "context", "the item is ready for the next step"));
            authenticate(OWNER, agentActorId);

            List<JsonNode> mentions = streamOf(readInbox(""), "mention");

            assertThat(bodiesOf(mentions))
                    .as("'WI152-AGENT' and 'wi152-agent' are the same actor: ActorService"
                            + " normalizes the handle, and the read normalizes the payload")
                    .containsExactly("shouted at me");
            assertThat(mentions.get(0).get("payload").get("to_handle").asText())
                    .isEqualTo("WI152-AGENT");
        }

        @Test
        @DisplayName("a handoff on MY item is reported once, in the comment stream")
        void handoffOnMyOwnItemIsNotDuplicated() throws Exception {
            Long id = createItem("WI152 my own handoff", publicProjectId);
            postComment(id, "handoff", "handing my own item on", Map.of("to_handle", STRANGER_HANDLE, "context", "the item is ready for the next step"));

            JsonNode inbox = readInbox("");

            assertThat(bodiesOf(streamOf(inbox, "comment"))).containsExactly("handing my own item on");
            assertThat(streamOf(inbox, "mention")).isEmpty();
        }
    }

    // ── AC 152: stream 4 ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC 152: items that slipped away")
    class ReleasedItems {

        @Test
        @DisplayName("an item whose lease expired is in the 'released' stream of its old holder")
        void expiredLeaseIsInReleasedStream() throws Exception {
            Long id = createClaimedItem("WI152 slipping away", publicProjectId);
            // The lease is moved into the past so that the reaper's own sweep produces the
            // event; no event row is written by hand here.
            jdbcTemplate.update("UPDATE work_items SET lease_expires_at = ? WHERE id = ?",
                    LocalDateTime.now().minusHours(2), id);

            assertThat(workItemLeaseReaper.releaseExpired()).isGreaterThanOrEqualTo(1);

            List<JsonNode> released = streamOf(readInbox(""), "released");

            assertThat(released).hasSize(1);
            assertThat(released.get(0).get("kind").asText()).isEqualTo("lease_expired");
            assertThat(released.get(0).get("workItemId").asLong()).isEqualTo(id);
            assertThat(released.get(0).get("title").asText()).isEqualTo("WI152 slipping away");
        }

        @Test
        @DisplayName("the item is gone from the 'item' stream once the reaper took it back")
        void releasedItemLeavesTheItemStream() throws Exception {
            Long id = createClaimedItem("WI152 taken back", publicProjectId);
            assertThat(idsOf(streamOf(readInbox(""), "item"))).containsExactly(id);

            jdbcTemplate.update("UPDATE work_items SET lease_expires_at = ? WHERE id = ?",
                    LocalDateTime.now().minusHours(2), id);
            workItemLeaseReaper.releaseExpired();

            assertThat(idsOf(streamOf(readInbox(""), "item"))).isEmpty();
            assertThat(idsOf(streamOf(readInbox(""), "released"))).hasSize(1);
        }

        @Test
        @DisplayName("'claim_released' is NOT a released item: its actor is the one who let go")
        void claimReleasedIsNotAReleasedItem() throws Exception {
            Long id = createClaimedItem("WI152 handed back", publicProjectId);
            transitionItem(id, "ready");

            // The event exists and it names this actor — as the actor that ACTED.
            assertThat(workItemEventRepository.findByActorIdAndIdGreaterThanOrderByIdAsc(
                            agentActorId, 0L, PageRequest.of(0, 50)))
                    .anySatisfy(event -> assertThat(event.getEvent()).isEqualTo("claim_released"));

            assertThat(streamOf(readInbox(""), "released"))
                    .as("a handoff I chose is not an item that slipped away from me")
                    .isEmpty();
        }
    }

    // ── Access: the rule, once, in the service ────────────────────────────────

    @Nested
    @DisplayName("Access: whose inbox this is")
    class Access {

        @Test
        @DisplayName("my own actor's inbox is mine")
        void ownActorInboxIsReadable() throws Exception {
            mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox"))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("an ADMIN user reads any actor's inbox")
        void adminReadsAnyInbox() throws Exception {
            // WIKI4AI-141: the ADMIN branch of the inbox rule is a human-session path;
            // an ADMIN-owned read/write token no longer inherits the account's role.
            authenticateSession(ADMIN);
            mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox"))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("another actor's inbox is 403")
        void foreignActorInboxIs403() throws Exception {
            authenticate(STRANGER, strangerActorId);
            mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("a credential that names no actor gets 403, not an empty 200")
        void credentialWithoutActorIs403() throws Exception {
            // A legacy JWT: authenticated, but its details name no actor.
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                    OWNER, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));

            mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("an actor that does not exist is 404")
        void missingActorIs404() throws Exception {
            mockMvc.perform(get("/api/v1/actors/99999999/inbox"))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("unseen and mark-seen follow the same rule")
        void unseenAndMarkSeenFollowTheSameRule() throws Exception {
            authenticate(STRANGER, strangerActorId);
            mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox/unseen"))
                    .andExpect(status().isForbidden());
            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isForbidden());
        }
    }

    // ── AC 152: limit ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC 152: limit — default 50, ceiling 50")
    class Limit {

        @Test
        @DisplayName("no limit means 50")
        void defaultLimitIs50() throws Exception {
            assertThat(readInbox("").get("limit").asInt()).isEqualTo(50);
        }

        @Test
        @DisplayName("limit=51, limit=0, limit=-1 and limit=abc are 400 naming 'limit'")
        void invalidLimitsAre400() throws Exception {
            for (String value : List.of("51", "0", "-1", "abc")) {
                String body = mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox?limit=" + value))
                        .andExpect(status().isBadRequest())
                        .andReturn().getResponse().getContentAsString();
                assertThat(body)
                        .as("limit=%s must name the parameter it rejected", value)
                        .contains("limit");
            }
        }

        @Test
        @DisplayName("limit=10000 is never a page size: it is refused, and the ceiling the"
                + " service can build is 50")
        void hugeLimitNeverBecomesAPageSize() throws Exception {
            for (int i = 0; i < 5; i++) {
                createClaimedItem("WI152 cap " + i, publicProjectId);
            }

            statistics.clear();
            mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox?limit=10000"))
                    .andExpect(status().isBadRequest());

            assertThat(statistics.getPrepareStatementCount())
                    .as("10000 never reaches a query: the request is refused before any"
                            + " statement is prepared")
                    .isZero();

            assertThat(ActorInboxService.class.getDeclaredField("MAX_LIMIT").getInt(null))
                    .as("the ceiling is a constant of the service, not only a controller check")
                    .isEqualTo(50);

            assertThatThrownBy(() -> actorInboxService.getInbox(agentActorId, null, 10000, OWNER))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("limit");
        }

        @Test
        @DisplayName("limit=50 is accepted, and a page of 60 assigned items returns 50")
        void pageIsCappedAt50Rows() throws Exception {
            mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox?limit=50"))
                    .andExpect(status().isOk());

            for (int i = 0; i < 60; i++) {
                createClaimedItem("WI152 bulk " + i, publicProjectId);
            }

            JsonNode inbox = readInbox("?limit=50");

            assertThat(streamOf(inbox, "item")).hasSize(50);
            // WIKI4AI-216: an item walked to 'claimed' also carries its backlog → ready
            // status comment, and the cap is per stream — 50 items plus 50 comments, not
            // 50 rows in total. The cap is what this test is about; the second stream is
            // asserted so the per-stream reading cannot be mistaken for an accident.
            assertThat(streamOf(inbox, "comment")).hasSize(50);
            assertThat(inbox.get("limit").asInt()).isEqualTo(50);
            assertThat(inbox.get("totalElements").asInt()).isEqualTo(100);
        }
    }

    // ── AC 152: ordering ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC 152: ordering — id inside a stream, created_at across streams")
    class Ordering {

        @Test
        @DisplayName("inside a stream the items are ordered by their monotone id")
        void eachStreamIsOrderedById() throws Exception {
            Long id = createItem("WI152 ordering", publicProjectId);
            for (int i = 0; i < 4; i++) {
                postComment(id, "note", "note " + i, null);
            }

            assertThat(idsOf(streamOf(readInbox(""), "comment"))).isSorted();
            assertThat(idsOf(streamOf(readInbox(""), "comment"))).hasSize(4);
        }

        @Test
        @DisplayName("across streams the order is created_at, not id — ids of different tables"
                + " are not the same moment")
        void mergedOrderIsChronologicalAndNotById() throws Exception {
            Long mine = createClaimedItem("WI152 mine", publicProjectId);

            // A comment row with a SMALL id and a LATE timestamp, written past the API. This
            // is exactly the case a merged-by-id order gets wrong.
            jdbcTemplate.update("INSERT INTO work_item_comments (work_item_id, author_actor_id,"
                            + " kind, body, created_at) VALUES (?, ?, ?, ?, ?)",
                    mine, agentActorId, "note", "written tomorrow", LocalDateTime.now().plusDays(1));

            Long later = createClaimedItem("WI152 later", publicProjectId);

            JsonNode inbox = readInbox("");
            List<JsonNode> all = new ArrayList<>();
            inbox.get("items").forEach(all::add);

            assertThat(all).extracting(node -> node.get("stream").asText())
                    .as("the future-dated comment is LAST even though its id is smaller than"
                            + " the comment before it")
                    // WIKI4AI-216: each of the two items also carries the status comment of
                    // its backlog → ready step, so the page is five rows instead of three.
                    // WIKI4AI-249 adds the 'ready → claimed' entry of each claim, making it
                    // seven. The property under test is untouched — the note written
                    // "tomorrow" is still the last row of the merged page.
                    .containsExactly("item", "comment", "comment", "item", "comment", "comment",
                            "comment");

            List<JsonNode> comments = streamOf(inbox, "comment");
            assertThat(bodiesOf(comments)).hasSize(5);
            assertThat(bodiesOf(comments).get(4))
                    .as("chronological merge: the note dated a day ahead is last")
                    .isEqualTo("written tomorrow");

            long noteId = comments.stream()
                    .filter(node -> "written tomorrow".equals(node.get("body").asText()))
                    .mapToLong(node -> node.get("id").asLong())
                    .findFirst().orElseThrow();
            long lastStatusCommentId = comments.get(3).get("id").asLong();
            assertThat(noteId)
                    .as("ordering the comment stream by id would put the note before a comment"
                            + " written a day earlier — which is why the merge is chronological")
                    .isLessThan(lastStatusCommentId);
        }

        @Test
        @DisplayName("the response carries created_at for every item of every stream")
        void everyItemCarriesCreatedAt() throws Exception {
            Long id = createClaimedItem("WI152 timestamps", publicProjectId);
            postComment(id, "note", "a note", null);

            JsonNode inbox = readInbox("");
            List<JsonNode> all = new ArrayList<>();
            inbox.get("items").forEach(all::add);

            assertThat(all).isNotEmpty();
            assertThat(all).allSatisfy(node -> assertThat(node.get("createdAt").asText()).isNotBlank());
        }
    }

    // ── AC 153: the marker ────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC 153: unseen events and the last_seen_event_id marker")
    class Marker {

        @Test
        @DisplayName("the marker column is on actors, nullable, with no default")
        void markerColumnIsOnActorsAndNullable() {
            List<Map<String, Object>> columns = jdbcTemplate.queryForList(
                    "SELECT table_name, column_name, is_nullable, column_default, data_type"
                            + " FROM information_schema.columns"
                            + " WHERE upper(column_name) = 'LAST_SEEN_EVENT_ID'");

            assertThat(columns)
                    .as("the deviation SPEC records: the marker belongs to the actor whose inbox"
                            + " it marks, not to the user behind it")
                    .hasSize(1);
            assertThat(columns.get(0).get("TABLE_NAME")).isEqualTo("ACTORS");
            assertThat(columns.get(0).get("IS_NULLABLE")).isEqualTo("YES");
            assertThat(columns.get(0).get("DATA_TYPE").toString().toUpperCase()).isEqualTo("BIGINT");
            assertThat(columns.get(0).get("COLUMN_DEFAULT"))
                    .as("no default: NULL has to mean 'never read', and a default would invent a"
                            + " position in the event sequence")
                    .isNull();

            assertThat(jdbcTemplate.queryForList(
                    "SELECT column_name FROM information_schema.columns"
                            + " WHERE upper(table_name) = 'USERS'"
                            + " AND upper(column_name) = 'LAST_SEEN_EVENT_ID'"))
                    .as("and nothing was added to users")
                    .isEmpty();
        }

        @Test
        @DisplayName("an actor that never read its inbox has a NULL marker, not 0")
        void freshActorHasNullMarker() {
            UnseenEventsDTO unseen = actorInboxService.getUnseen(agentActorId, OWNER);

            assertThat(unseen.getLastSeenEventId()).isNull();
            assertThat(marker()).isNull();
        }

        @Test
        @DisplayName("unseen reports the count and the ids of this actor's events")
        void unseenReportsCountAndIds() throws Exception {
            createItem("WI152 unseen one", publicProjectId);
            createItem("WI152 unseen two", publicProjectId);

            UnseenEventsDTO unseen = actorInboxService.getUnseen(agentActorId, OWNER);

            assertThat(unseen.getCount()).isEqualTo(2);
            assertThat(unseen.getEventIds()).hasSize(2);
            assertThat(unseen.getEventIds()).isSorted();
            assertThat(unseen.getNewestEventId()).isEqualTo(unseen.getEventIds().get(1));
            assertThat(unseen.getLastSeenEventId()).isNull();
        }

        @Test
        @DisplayName("mark-seen, then unseen → 0")
        void markSeenEmptiesTheUnseenCount() throws Exception {
            createItem("WI152 mark one", publicProjectId);
            createItem("WI152 mark two", publicProjectId);

            assertThat(actorInboxService.getUnseen(agentActorId, OWNER).getCount()).isPositive();

            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen"))
                    .andExpect(status().isNoContent());

            UnseenEventsDTO after = actorInboxService.getUnseen(agentActorId, OWNER);
            assertThat(after.getCount()).isZero();
            assertThat(after.getEventIds()).isEmpty();
            assertThat(after.getLastSeenEventId())
                    .as("the first mark advances to the highest id, not to 0")
                    .isEqualTo(after.getNewestEventId())
                    .isPositive();
        }

        @Test
        @DisplayName("mark-seen is idempotent: a second call changes nothing and is not an error")
        void markSeenIsIdempotent() throws Exception {
            createItem("WI152 idempotent", publicProjectId);

            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen"))
                    .andExpect(status().isNoContent());
            Long markerAfterFirst = marker();

            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen"))
                    .andExpect(status().isNoContent());

            assertThat(marker()).isEqualTo(markerAfterFirst);
            assertThat(actorInboxService.getUnseen(agentActorId, OWNER).getCount()).isZero();
        }

        @Test
        @DisplayName("eventId=999999999 cannot push the marker into the future")
        void markerCannotBeAdvancedBeyondTheHighestExistingEvent() throws Exception {
            createItem("WI152 clamp", publicProjectId);
            Long newest = actorInboxService.getUnseen(agentActorId, OWNER).getNewestEventId();

            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"eventId\": 999999999}"))
                    .andExpect(status().isNoContent());

            assertThat(marker())
                    .as("the server decides the marker: nobody may acknowledge events that do"
                            + " not exist yet")
                    .isEqualTo(newest)
                    .isLessThan(999999999L);
        }

        @Test
        @DisplayName("the marker never moves backwards")
        void markerNeverMovesBackwards() throws Exception {
            createItem("WI152 backwards", publicProjectId);
            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen"))
                    .andExpect(status().isNoContent());
            Long marker = marker();

            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"eventId\": 1}"))
                    .andExpect(status().isNoContent());

            assertThat(marker()).isEqualTo(marker);
        }

        @Test
        @DisplayName("an actor with no events keeps a NULL marker instead of inventing 0")
        void noEventsMeansNoMarker() throws Exception {
            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen"))
                    .andExpect(status().isNoContent());

            assertThat(marker()).isNull();
            UnseenEventsDTO unseen = actorInboxService.getUnseen(agentActorId, OWNER);
            assertThat(unseen.getCount()).isZero();
            assertThat(unseen.getNewestEventId()).isNull();
        }

        @Test
        @DisplayName("reading the inbox does not acknowledge anything")
        void readingTheInboxDoesNotMoveTheMarker() throws Exception {
            createItem("WI152 read only", publicProjectId);
            long unseenBefore = actorInboxService.getUnseen(agentActorId, OWNER).getCount();

            readInbox("");
            readInbox("");

            assertThat(marker()).isNull();
            assertThat(actorInboxService.getUnseen(agentActorId, OWNER).getCount()).isEqualTo(unseenBefore);
        }

        private Long marker() {
            return actorRepository.findById(agentActorId).orElseThrow().getLastSeenEventId();
        }
    }

    // ── AC 154: constant statement count ──────────────────────────────────────

    @Nested
    @DisplayName("AC 154: one inbox read, a constant number of statements")
    class NoNPlusOne {

        @Test
        @DisplayName("N=1 and N=20 items execute the same number of statements")
        void statementCountDoesNotGrowWithTheNumberOfItems() throws Exception {
            // The same shape in both measurements: one handoff from the other agent, and N of
            // my items, each with a comment of its own. The comment stream is ONE query over
            // N item ids, and the titles are ONE query over the same ids.
            authenticate(STRANGER, strangerActorId);
            Long handedOver = createItem("WI152 handed over", publicProjectId);
            postComment(handedOver, "handoff", "take this", Map.of("to_handle", AGENT_HANDLE, "context", "the item is ready for the next step"));
            authenticate(OWNER, agentActorId);

            Long first = createClaimedItem("WI152 n+1 0", publicProjectId);
            postComment(first, "note", "comment on item 0", null);
            long singleItem = measureInboxRead(1);

            for (int i = 1; i < 20; i++) {
                Long id = createClaimedItem("WI152 n+1 " + i, publicProjectId);
                postComment(id, "note", "comment on item " + i, null);
            }
            long twentyItems = measureInboxRead(20);

            // Printed so the two numbers the AC asks for are in the build output and can be
            // quoted, not just asserted.
            System.out.printf("WIKI4AI-154 N+1 proof: N=1 -> %d statements, N=20 -> %d statements%n",
                    singleItem, twentyItems);

            assertThat(twentyItems)
                    .as("20 items with 20 comments and 1 handoff: the same number of statements"
                            + " as 1 item with 1 comment. A comment query per item — the N+1"
                            + " AC 154 forbids — would have made this number grow with N.")
                    .isEqualTo(singleItem);
            // The ceiling is not a magic number: it is one keyset query per inbox stream
            // plus a fixed handful of lookups. Four streams measured at most 12. WIKI4AI-230
            // added a fifth stream ('events'), which costs exactly one more query, and
            // WIKI4AI-246 a sixth ('escalation'), one more again — here the fixture project
            // names no escalation actor, so the stream costs the single policy lookup that
            // discovers that and stops. An actor who IS named pays up to three more reads
            // (the items of those projects, the questions on them, their answers); what keeps
            // AC 154 true either way is the assertion above: the number does not move with N.
            //
            // WIKI4AI-213 raises the ceiling by exactly one, to 15: the 'mention' stream now
            // has a second half — comments that named this actor in their text — and that
            // half is ONE keyset query over work_item_comment_mentions, not a query per
            // comment. The assertion above is what proves it: 20 mentions would still measure
            // the same 15 as one.
            //
            // WIKI4AI-251 MR2 raises it by one more, to 16. The seventh stream
            // ('window_closing') is derived rather than stored, and deriving it costs one
            // read here: the availability lookup that discovers this actor has no schedule,
            // which is where the stream stops. An actor that DOES have a schedule pays one
            // more still — the lookup of its not-yet-finished overrides — and that number is
            // fixed by the subject, not by the inbox: it does not move when the inbox grows
            // from one item to twenty, which is the assertion above and the only one AC 154
            // actually makes.
            //
            // WIKI4AI-151 raises it by one more, to 17. The eighth stream ('vault') is a
            // projection of vault_read_audit and costs exactly one keyset query: the audit
            // page for this owner's vault, filtered to granted sensitive single-entry rows
            // that are not this actor's own reads. The handle of each announced reader is
            // ONE findAllById over the readers kept on the page — the same arrangement as
            // the titles of the comment stream — so twenty readers would still measure the
            // same 17, which is what the assertion above proves. An actor whose owner is
            // null pays zero: the stream stops before the query.
            //
            // WIKI4AI-269 raises it by one more, to 18. The ninth stream
            // ('question_answered') is a projection of work_item_comments through the
            // answer-link column V32 added, and it costs exactly one keyset query: the
            // page of decisions that carry an answer link. The two follow-up reads it can
            // need — the question rows the page names (ONE findAllById) and the mention
            // rows for the deduplication (ONE lookup by comment ids and reader) — fire
            // only when that page has rows, and they are constant in the number of rows,
            // so twenty answered questions would still measure the same number as one.
            // Here the fixture has no answered question at all: the page is empty, both
            // follow-ups are skipped, and the stream costs the single keyset query.
            assertThat(singleItem)
                    .as("and the constant is small: a handful of reads, not a read per row")
                    .isBetween(1L, 18L);
        }

        /** One inbox read, measured as the statements Hibernate prepared for it. */
        private long measureInboxRead(int expectedItems) throws Exception {
            statistics.clear();
            JsonNode inbox = readInbox("?limit=50");
            long statements = statistics.getPrepareStatementCount();

            assertThat(streamOf(inbox, "item")).hasSize(expectedItems);
            return statements;
        }
    }

    // ── AC 154: proofs about how the reads are written ────────────────────────

    @Nested
    @DisplayName("AC 154: proofs")
    class Proofs {

        @Test
        @DisplayName("WorkItemCommentRepository and WorkItemEventRepository declare no @Query,"
                + " so neither can pattern-match a payload")
        void inboxRepositoriesDeclareNoQueryAnnotation() {
            for (Class<?> repository : List.of(WorkItemCommentRepository.class,
                    WorkItemEventRepository.class)) {
                for (Method method : repository.getDeclaredMethods()) {
                    assertThat(method.isAnnotationPresent(
                            org.springframework.data.jpa.repository.Query.class))
                            .as("%s of %s: every read of these two tables is a derived query,"
                                    + " which is what 'the payload TEXT is never pattern-matched'"
                                    + " means in this codebase", method.getName(),
                                    repository.getSimpleName())
                            .isFalse();
                }
            }
        }

        @Test
        @DisplayName("no inbox read uses OFFSET, and no inbox read pattern-matches")
        void noInboxReadUsesOffsetOrLike() {
            for (Class<?> repository : List.of(WorkItemRepository.class,
                    WorkItemCommentRepository.class, WorkItemEventRepository.class)) {
                for (Method method : repository.getDeclaredMethods()) {
                    String name = method.getName().toLowerCase();
                    assertThat(name)
                            .as("%s of %s must paginate by keyset and match whole values"
                                    + " (AC 154)", method.getName(), repository.getSimpleName())
                            .doesNotContain("offset")
                            .doesNotContain("like")
                            .doesNotContain("containing")
                            .doesNotContain("starting");
                }
            }

            for (Method method : WorkItemRepository.class.getDeclaredMethods()) {
                org.springframework.data.jpa.repository.Query query =
                        method.getAnnotation(org.springframework.data.jpa.repository.Query.class);
                if (query != null && method.getName().startsWith("findIds")) {
                    assertThat(query.value().toLowerCase())
                            .as("%s JPQL: the id projections the inbox scopes its comment reads"
                                    + " with", method.getName())
                            .doesNotContain("offset")
                            .doesNotContain(" like ");
                }
            }
        }

        @Test
        @DisplayName("the inbox service reaches the database only through repositories")
        void inboxServiceHasNoRawDatabaseHandle() {
            for (Field field : ActorInboxService.class.getDeclaredFields()) {
                String type = field.getType().getName();
                assertThat(type)
                        .as("ActorInboxService field %s: the keyset shape of AC 154 has to stay"
                                + " visible in the repository interface, not hidden in SQL",
                                field.getName())
                        .doesNotContain("JdbcTemplate")
                        .doesNotContain("EntityManager")
                        .doesNotContain("SessionFactory");
            }
        }

        @Test
        @DisplayName("the inbox DTOs carry LocalDateTime, never Instant (SPEC rule 11b)")
        void inboxDtosUseLocalDateTime() {
            for (Class<?> dto : List.of(com.wiki4ai.dto.InboxItemDTO.class,
                    com.wiki4ai.dto.InboxResponseDTO.class, com.wiki4ai.dto.UnseenEventsDTO.class)) {
                for (Field field : dto.getDeclaredFields()) {
                    assertThat(field.getType().getName())
                            .as("%s of %s", field.getName(), dto.getSimpleName())
                            .doesNotContain("java.time.Instant")
                            .doesNotContain("java.util.Date");
                }
            }
        }

        @Test
        @DisplayName("nothing in the inbox path is scheduled, pushed or asynchronous")
        void inboxPathHasNoPushOrScheduling() {
            for (Class<?> clazz : List.of(ActorInboxService.class,
                    com.wiki4ai.controller.ActorInboxController.class)) {
                for (Method method : clazz.getDeclaredMethods()) {
                    assertThat(method.getAnnotations())
                            .as("%s of %s: the inbox is polled; nothing here may be @Scheduled"
                                    + " or @Async", method.getName(), clazz.getSimpleName())
                            .noneSatisfy(annotation -> assertThat(annotation.toString())
                                    .containsAnyOf("Scheduled", "Async"));
                }
            }
        }
    }

    // ── WIKI4AI-246: the sixth stream ─────────────────────────────────────────

    /**
     * The question that stopped being the assignee's problem and became the escalation
     * actor's.
     *
     * <p>What the card promised is that an agent never waits forever: a question carries a
     * deadline and a fallback, and when the deadline passes without an answer the question
     * has to reach the actor who can answer it, not sit on the item where it was asked.
     * The stream is computed, like every other stream here — no scheduler, no push, which
     * the test above enforces for the whole inbox path.
     *
     * <p>The fixtures reuse the outer class: the escalation actor is the second agent of
     * the public project, so the only thing this nested class adds is the policy row that
     * names it. That row cascades with the project (V31), so {@code cleanState()} removes
     * it and this class has no cleanup of its own.
     */
    @Nested
    @DisplayName("WIKI4AI-246: escalated questions — an expired question finds the escalation actor")
    class EscalatedQuestions {

        @Test
        @DisplayName("open question whose deadline passed arrives in the escalation actor's inbox")
        void expiredOpenQuestionReachesTheEscalationActor() throws Exception {
            escalateTo(strangerActorId);
            Long itemId = createItem("WI246 which field wins", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_QUESTION,
                    "Which field wins when both are set?",
                    questionPayload(LocalDate.now(ZoneOffset.UTC).minusDays(2).toString()));

            authenticate(STRANGER, strangerActorId);
            List<JsonNode> escalated =
                    streamOf(readInbox(strangerActorId, ""), InboxItemDTO.STREAM_ESCALATION);

            assertThat(bodiesOf(escalated))
                    .as("the escalation actor is the reader this stream exists for")
                    .containsExactly("Which field wins when both are set?");
            JsonNode item = escalated.get(0);
            assertThat(item.get("kind").asText())
                    .isEqualTo(WorkItemCommentContract.KIND_QUESTION);
            assertThat(item.get("workItemId").asLong()).isEqualTo(itemId);
            assertThat(item.get("title").asText())
                    .as("the actor has to know which item to answer on")
                    .isEqualTo("WI246 which field wins");
            assertThat(item.get("payload").get(WorkItemCommentContract.QUESTION_DEFAULT_FIELD).asText())
                    .as("the fallback travels with the question — escalating without it would"
                            + " send the actor to decide without the agreement the asker wrote")
                    .isEqualTo("take the recommended option");
        }

        @Test
        @DisplayName("a deadline that has not come yet escalates nothing")
        void futureDeadlineDoesNotEscalate() throws Exception {
            escalateTo(strangerActorId);
            Long itemId = createItem("WI246 still open", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_QUESTION,
                    "Answer me next week, please",
                    questionPayload(LocalDate.now(ZoneOffset.UTC).plusDays(3).toString()));

            authenticate(STRANGER, strangerActorId);
            assertThat(streamOf(readInbox(strangerActorId, ""), InboxItemDTO.STREAM_ESCALATION))
                    .as("a question that can still be answered by its assignee is not yet"
                            + " anybody else's problem")
                    .isEmpty();
        }

        @Test
        @DisplayName("an answered question stops escalating even though its deadline passed")
        void answeredQuestionStopsEscalating() throws Exception {
            escalateTo(strangerActorId);
            Long itemId = createItem("WI246 answered late", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_QUESTION,
                    "Was it A or B?",
                    questionPayload(LocalDate.now(ZoneOffset.UTC).minusDays(1).toString()));
            Long questionId = workItemCommentRepository
                    .findByWorkItemIdInAndKindOrderByCreatedAtAscIdAsc(
                            List.of(itemId), WorkItemCommentContract.KIND_QUESTION)
                    .get(0).getId();
            postComment(itemId, WorkItemCommentContract.KIND_DECISION, "It was B.",
                    Map.of("what", "B", "why", "the contract says so",
                            "applies_to", "WI246 answered late",
                            WorkItemCommentService.ANSWERS_QUESTION_FIELD, questionId));

            authenticate(STRANGER, strangerActorId);
            assertThat(streamOf(readInbox(strangerActorId, ""), InboxItemDTO.STREAM_ESCALATION))
                    .as("an answer is an answer, even a late one; re-announcing it would train"
                            + " the actor to ignore the stream")
                    .isEmpty();
        }

        @Test
        @DisplayName("a deadline nobody can read never escalates")
        void unreadableDeadlineNeverEscalates() throws Exception {
            escalateTo(strangerActorId);
            Long itemId = createItem("WI246 vague deadline", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_QUESTION,
                    "Due 'soon-ish', answer by then",
                    questionPayload(LocalDate.now(ZoneOffset.UTC).minusDays(1).toString()));

            // The contract refuses an unreadable deadline at the door (422), so the row this
            // rule needs has to be written the way the domain forbids — the same licence this
            // class already claims for deleting comments. Such a row can exist in the wild:
            // it predates the contract, or an ADMIN edited the payload after the fact.
            jdbcTemplate.update("UPDATE work_item_comments SET payload = ?"
                            + " WHERE work_item_id = ? AND kind = 'question'",
                    "{\"blocking\": true, \"deadline\": \"soon-ish\","
                            + " \"default_if_no_answer\": \"take the recommended option\"}",
                    itemId);

            authenticate(STRANGER, strangerActorId);
            assertThat(streamOf(readInbox(strangerActorId, ""), InboxItemDTO.STREAM_ESCALATION))
                    .as("escalating on a date the asker never wrote would put the escalation"
                            + " actor's name on a deadline that does not exist")
                    .isEmpty();
        }

        @Test
        @DisplayName("an actor no policy names sees no escalation, and the other streams are untouched")
        void actorWithoutPolicySeesNothingExtra() throws Exception {
            escalateTo(strangerActorId);
            Long itemId = createItem("WI246 for the director", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_QUESTION,
                    "Only the director knows",
                    questionPayload(LocalDate.now(ZoneOffset.UTC).minusDays(5).toString()));

            // The asker holds the item's project and wrote the question, but no policy names
            // them — the question must not escalate back to the person who asked it.
            List<JsonNode> own = streamOf(readInbox(agentActorId, ""), InboxItemDTO.STREAM_ESCALATION);
            assertThat(own).isEmpty();
            assertThat(streamOf(readInbox(agentActorId, ""), InboxItemDTO.STREAM_COMMENT))
                    .as("adding a stream must not change what the existing streams return")
                    .isNotEmpty();
        }

        @Test
        @DisplayName("a cursor written before this stream existed is still accepted, and the new one carries six positions")
        void oldCursorStillWorks() throws Exception {
            escalateTo(strangerActorId);
            Long itemId = createItem("WI246 cursor", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_QUESTION,
                    "Expired and waiting",
                    questionPayload(LocalDate.now(ZoneOffset.UTC).minusDays(1).toString()));

            // A cursor exactly as this service emitted it before WIKI4AI-246: five positions,
            // no 'escalation'. WIKI4AI-230 established the rule for the fifth position and
            // this is the same promise to the same kind of reader — an agent mid-pagination
            // did nothing wrong by holding a cursor.
            String fivePositions = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                    "item:0,comment:0,mention:0,released:0,events:0".getBytes(java.nio.charset.StandardCharsets.UTF_8));

            authenticate(STRANGER, strangerActorId);
            JsonNode page = readInbox(strangerActorId, "?cursor=" + fivePositions);
            assertThat(bodiesOf(streamOf(page, InboxItemDTO.STREAM_ESCALATION)))
                    .as("a missing position means 0: the stream is re-read from its start,"
                            + " late but never lost")
                    .containsExactly("Expired and waiting");

            String emitted = new String(java.util.Base64.getUrlDecoder().decode(
                    page.get("nextCursor").asText()), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(emitted)
                    .as("what this service emits always carries every position, so the next"
                            + " read resumes instead of repeating")
                    .contains("escalation:");
        }

        /**
         * WIKI4AI-245 read against WIKI4AI-246: the hygiene keys are keys of a comment
         * payload, and an escalation row is a comment row. A key that hides a comment
         * cannot go inert at the edge of a newer stream, or the same expired statement is
         * shown to one reader and hidden from another depending on which stream carried it.
         */
        @Test
        @DisplayName("an escalation whose expires_at passed is hidden, and the page counts it")
        void expiredEscalationIsHiddenAndCounted() throws Exception {
            escalateTo(strangerActorId);
            Long itemId = createItem("WI246 hygiene expired", publicProjectId);
            Map<String, Object> payload =
                    questionPayload(LocalDate.now(ZoneOffset.UTC).minusDays(2).toString());
            payload.put(WorkItemCommentContract.EXPIRES_AT_FIELD,
                    java.time.Instant.now().minusSeconds(3600).toString());
            postComment(itemId, WorkItemCommentContract.KIND_QUESTION,
                    "Asked, overdue, and no longer worth asking", payload);

            authenticate(STRANGER, strangerActorId);
            JsonNode page = readInbox(strangerActorId, "");

            assertThat(streamOf(page, InboxItemDTO.STREAM_ESCALATION))
                    .as("the deadline made it an escalation; the expiry says nobody should"
                            + " be asked to answer it any more")
                    .isEmpty();
            assertThat(page.get("expiredCount").asInt())
                    .as("this row WAS a candidate for the page, so hiding it is reported —"
                            + " in the same tally the comment and mention streams feed")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("a newer comment that supersedes the question withdraws its escalation")
        void supersededEscalationIsHiddenAndCounted() throws Exception {
            escalateTo(strangerActorId);
            Long itemId = createItem("WI246 hygiene superseded", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_QUESTION,
                    "Which field wins when both are set?",
                    questionPayload(LocalDate.now(ZoneOffset.UTC).minusDays(2).toString()));
            Long questionId = workItemCommentRepository
                    .findByWorkItemIdInAndKindOrderByCreatedAtAscIdAsc(
                            List.of(itemId), WorkItemCommentContract.KIND_QUESTION)
                    .get(0).getId();
            postComment(itemId, WorkItemCommentContract.KIND_NOTE,
                    "Nobody has to decide: the field was removed.",
                    Map.of(WorkItemCommentContract.SUPERSEDES_LIST_FIELD, List.of(questionId)));

            authenticate(STRANGER, strangerActorId);
            JsonNode page = readInbox(strangerActorId, "");

            assertThat(streamOf(page, InboxItemDTO.STREAM_ESCALATION))
                    .as("the question was replaced by a newer statement about the same item;"
                            + " escalating a question that no longer needs an answer is noise")
                    .isEmpty();
            assertThat(page.get("supersededCount").asInt()).isEqualTo(1);
        }

        @Test
        @DisplayName("an escalated question ranks with the questions: directive, then question, then the rest")
        void escalatedQuestionRanksWithQuestions() throws Exception {
            escalateTo(strangerActorId);
            Long asked = createItem("WI246 hygiene order asked", publicProjectId);
            postComment(asked, WorkItemCommentContract.KIND_QUESTION, "Which option wins?",
                    questionPayload(LocalDate.now(ZoneOffset.UTC).minusDays(1).toString()));

            authenticate(STRANGER, strangerActorId);
            Long held = createClaimedItem("WI246 hygiene order held", publicProjectId);
            postComment(held, WorkItemCommentContract.KIND_NOTE, "New plan: option B",
                    Map.of(WorkItemCommentContract.RESETS_QUEUE_FIELD, true));
            postComment(held, WorkItemCommentContract.KIND_NOTE, "Carry on with A", null);

            JsonNode page = readInbox(strangerActorId, "");
            List<String> order = new ArrayList<>();
            page.get("items").forEach(node -> order.add(node.get("stream").asText() + " "
                    + node.path("body").asText(node.path("kind").asText())));

            // The directive opens the page, the overdue question is next, and the ordinary
            // rows keep the chronological order of WIKI4AI-152 inside their group. The
            // grouping is a property of this list only: the cursor of every stream still
            // advanced over the rows scanned, which the cursor tests of WIKI4AI-152 guard.
            assertThat(order).containsExactly(
                    "comment New plan: option B",
                    "escalation Which option wins?",
                    "item claimed",
                    "comment Carry on with A");
        }

        /** The policy row that makes {@code actorId} the escalation actor of the public project. */
        private void escalateTo(Long actorId) {
            projectEscalationPolicyRepository.save(ProjectEscalationPolicy.builder()
                    .projectId(publicProjectId)
                    .directorActorId(actorId)
                    .reservedCategories(ProjectEscalationPolicy.EMPTY_CATEGORIES)
                    .mandate("decides what the card cannot")
                    .build());
        }

        /**
         * A question payload the contract accepts: blocking, deadline and the fallback are
         * required (WIKI4AI-246), so every question in these tests carries all three and only
         * the deadline varies.
         */
        private Map<String, Object> questionPayload(String deadline) {
            Map<String, Object> payload = new HashMap<>();
            payload.put(WorkItemCommentContract.QUESTION_BLOCKING_FIELD, true);
            payload.put(WorkItemCommentContract.QUESTION_DEADLINE_FIELD, deadline);
            payload.put(WorkItemCommentContract.QUESTION_DEFAULT_FIELD, "take the recommended option");
            return payload;
        }
    }

    /**
     * WIKI4AI-238: the same escalation stream now carries undecided approval requests.
     *
     * <p>The incident the card names is a manager that stood 68 minutes on a permission
     * request nobody saw. A {@code question} waits behind its deadline by design (WIKI4AI-246);
     * an {@code approval_request} has no deadline — the agent is blocked the moment it asks —
     * so the request reaches the escalation actor the project's policy names at once, and a
     * decision through the 240 door closes it. The answer travels back to the asking agent
     * through the existing comment stream: no new read, no new kind.
     *
     * <p>The escalation actor here is a <b>human</b> actor — the realistic director — which
     * also lets the decision be posted by the same actor the stream exists for.
     */
    @Nested
    @DisplayName("WIKI4AI-238: an undecided approval_request finds the escalation actor at once")
    class PendingApprovals {

        @Test
        @DisplayName("a pending approval_request arrives in the escalation actor's inbox with no deadline to wait for")
        void pendingApprovalReachesTheEscalationActorAtOnce() throws Exception {
            Long humanId = escalateToHuman();
            Long itemId = createItem("WI238 enable kvm", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_APPROVAL_REQUEST,
                    "Enable /dev/kvm on the .219 runner", approvalPayload());

            authenticate(STRANGER, humanId);
            JsonNode page = readInbox(humanId, "");
            List<JsonNode> escalated = streamOf(page, InboxItemDTO.STREAM_ESCALATION);

            assertThat(bodiesOf(escalated))
                    .as("the card's acceptance: within a minute of asking, the request sits "
                            + "with the actor the policy named — no deadline gates it")
                    .containsExactly("Enable /dev/kvm on the .219 runner");
            JsonNode row = escalated.get(0);
            assertThat(row.get("kind").asText())
                    .isEqualTo(WorkItemCommentContract.KIND_APPROVAL_REQUEST);
            assertThat(row.get("workItemId").asLong()).isEqualTo(itemId);
            assertThat(row.get("title").asText())
                    .as("the decider has to know which item to answer on")
                    .isEqualTo("WI238 enable kvm");
            assertThat(row.get("payload").get("host").asText()).isEqualTo("alpha2");
            assertThat(row.get("payload").get("command").asText())
                    .as("the six contract fields travel with the row — the decision is made "
                            + "from the record alone, exactly as WIKI4AI-240 promised")
                    .isEqualTo("modprobe kvm");
            String emitted = new String(java.util.Base64.getUrlDecoder().decode(
                    page.get("nextCursor").asText()), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(emitted)
                    .as("the escalation position advanced over the scanned row")
                    .contains("escalation:");
        }

        @Test
        @DisplayName("the decision closes the escalation and reaches the asking agent through the comment stream")
        void decisionClosesTheEscalationAndAnswersTheSession() throws Exception {
            Long humanId = escalateToHuman();
            Long itemId = createItem("WI238 decided", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_APPROVAL_REQUEST,
                    "Restart the docker daemon", approvalPayload());
            Long requestId = workItemCommentRepository
                    .findByWorkItemIdInAndKindOrderByCreatedAtAscIdAsc(
                            List.of(itemId), WorkItemCommentContract.KIND_APPROVAL_REQUEST)
                    .get(0).getId();

            authenticate(STRANGER, humanId);
            mockMvc.perform(post("/api/v1/work-items/" + itemId + "/approvals/" + requestId + "/decision")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"decision\": \"approve\", \"reason\": \"runner needs kvm\"}"))
                    .andExpect(status().isOk());

            assertThat(streamOf(readInbox(humanId, ""), InboxItemDTO.STREAM_ESCALATION))
                    .as("a decided request is nobody's open escalation anymore")
                    .isEmpty();

            // The asking agent (the item's creator) reads the answer back through the
            // existing comment stream — the card's "odpoveď ide späť do relácie", with no
            // new read path and no push.
            authenticate(OWNER, agentActorId);
            List<JsonNode> mine = streamOf(readInbox(agentActorId, ""), InboxItemDTO.STREAM_COMMENT);
            assertThat(bodiesOf(mine))
                    .as("the decision comment reaches the session that asked")
                    .anyMatch(body -> body.contains("approved"));
        }

        @Test
        @DisplayName("a question with a future deadline still escalates only after it, while the approval escalates now")
        void questionRuleIsUntouchedBesideTheApproval() throws Exception {
            Long humanId = escalateToHuman();
            Long itemId = createItem("WI238 both kinds", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_QUESTION,
                    "Answer me next week, please",
                    questionPayloadOf(LocalDate.now(ZoneOffset.UTC).plusDays(3).toString()));
            postComment(itemId, WorkItemCommentContract.KIND_APPROVAL_REQUEST,
                    "Open port 8086 on the runner", approvalPayload());

            authenticate(STRANGER, humanId);
            List<JsonNode> escalated = streamOf(readInbox(humanId, ""), InboxItemDTO.STREAM_ESCALATION);

            assertThat(bodiesOf(escalated))
                    .as("WIKI4AI-246's deadline rule is regression-frozen: the future question"
                            + " waits, the approval does not")
                    .containsExactly("Open port 8086 on the runner");
            assertThat(escalated.get(0).get("kind").asText())
                    .isEqualTo(WorkItemCommentContract.KIND_APPROVAL_REQUEST);
        }

        @Test
        @DisplayName("an actor no policy names sees no approval rows")
        void approvalWithoutPolicyNamesNobody() throws Exception {
            Long itemId = createItem("WI238 unowned", publicProjectId);
            postComment(itemId, WorkItemCommentContract.KIND_APPROVAL_REQUEST,
                    "Anything at all", approvalPayload());

            authenticate(STRANGER, strangerActorId);
            assertThat(streamOf(readInbox(strangerActorId, ""), InboxItemDTO.STREAM_ESCALATION))
                    .as("routing is the escalation policy's decision, not a broadcast")
                    .isEmpty();
        }

        /** A human actor, member of the public project, named by its escalation policy. */
        private Long escalateToHuman() {
            Actor human = new Actor();
            human.setHandle("w238-director");
            human.setKind(Actor.KIND_HUMAN);
            human.setStatus(Actor.STATUS_ACTIVE);
            human.setOwnerUserId(userIdOf(STRANGER));
            Long humanId = actorRepository.save(human).getId();
            addProjectActor(publicProjectId, humanId, ProjectActor.ROLE_WORKER);
            projectEscalationPolicyRepository.save(ProjectEscalationPolicy.builder()
                    .projectId(publicProjectId)
                    .directorActorId(humanId)
                    .reservedCategories(ProjectEscalationPolicy.EMPTY_CATEGORIES)
                    .mandate("decides host changes")
                    .build());
            return humanId;
        }

        /** The six required fields of WIKI4AI-240; the contract refuses anything less. */
        private Map<String, Object> approvalPayload() {
            Map<String, Object> payload = new HashMap<>();
            payload.put("host", "alpha2");
            payload.put("command", "modprobe kvm");
            payload.put("reason", "the runner cannot start VMs without it");
            payload.put("risk", "low: module load only");
            payload.put("rollback", "rmmod kvm");
            payload.put("verification", "ls /dev/kvm exists");
            return payload;
        }

        /** Same payload shape as the 246 class builds; duplicated rather than shared across nested scopes. */
        private Map<String, Object> questionPayloadOf(String deadline) {
            Map<String, Object> payload = new HashMap<>();
            payload.put(WorkItemCommentContract.QUESTION_BLOCKING_FIELD, true);
            payload.put(WorkItemCommentContract.QUESTION_DEADLINE_FIELD, deadline);
            payload.put(WorkItemCommentContract.QUESTION_DEFAULT_FIELD, "take the recommended option");
            return payload;
        }
    }

    /**
     * WIKI4AI-238 part 2 (D-100): the undecided approval also becomes the project
     * OWNER's problem once its escalation deadline passed — and only that.
     *
     * <p>The ruling the card was waiting for: {@code deadline} is an optional key of
     * the {@code approval_request} payload (same key as {@code question}), and an
     * elapsed deadline changes <b>who is told, never what is true</b>. No auto-resolve:
     * the decision door stays the human one of WIKI4AI-240, the work item's status and
     * every comment byte are untouched by a deadline passing. The telling travels
     * through the sixth (escalation) stream — same stream, same shape, same cursor —
     * and because the stream is derived and the cursor advances over scanned rows,
     * N polls produce exactly one escalation entry, never a pile.
     *
     * <p>The fixtures: the public project is owned by {@code OWNER}; its policy names a
     * human director (the !88 behavior, asserted unchanged); a second human actor
     * belongs to {@code OWNER} and is the owner's human — the reader this stage exists
     * for. The asking agent is unchanged from the 240 fixtures.
     */
    @Nested
    @DisplayName("WIKI4AI-238 part 2: an undecided approval reaches the owner after its deadline — and nothing else")
    class OwnerEscalationAfterDeadline {

        private Long directorId;
        private Long ownerHumanId;

        @BeforeEach
        void wireEscalation() {
            // The director: a human actor of STRANGER, member of the project, named by
            // the policy — exactly the !88 fixture, so "director sees it at once" is
            // asserted against the same shape that shipped, not a new one.
            directorId = actorRepository.save(humanActor("wi238b-director", STRANGER)).getId();
            addProjectActor(publicProjectId, directorId, ProjectActor.ROLE_WORKER);
            // The owner's human: the project's owner is OWNER (createProject above), so
            // the human actor owned by OWNER is the one this stage must reach.
            ownerHumanId = actorRepository.save(humanActor("wi238b-owner-human", OWNER)).getId();
            projectEscalationPolicyRepository.save(ProjectEscalationPolicy.builder()
                    .projectId(publicProjectId)
                    .directorActorId(directorId)
                    .reservedCategories(ProjectEscalationPolicy.EMPTY_CATEGORIES)
                    .mandate("decides host changes")
                    .build());
        }

        private Actor humanActor(String handle, String ownerUsername) {
            Actor actor = new Actor();
            actor.setHandle(handle);
            actor.setKind(Actor.KIND_HUMAN);
            actor.setStatus(Actor.STATUS_ACTIVE);
            actor.setOwnerUserId(userIdOf(ownerUsername));
            return actor;
        }

        @Test
        @DisplayName("no deadline written: director sees the request at once, owner sees nothing yet (default budget)")
        void withoutDeadlineBehaviorIsExactlyWhatShipped() throws Exception {
            Long item = createItem("WI238b no deadline", publicProjectId);
            Long request = postCommentReturnId(item, approvalPayloadOf("modprobe kvm"));

            authenticate(STRANGER, directorId);
            JsonNode directorPage = readInbox(directorId, "");
            assertThat(bodiesOf(streamOf(directorPage, "escalation")))
                    .as("!88 unchanged: the director is named the moment the agent asks")
                    .containsExactly("modprobe kvm");

            authenticate(OWNER, ownerHumanId);
            JsonNode ownerPage = readInbox(ownerHumanId, "");
            assertThat(streamOf(ownerPage, "escalation"))
                    .as("the default budget (30 min) has not run out — the owner is not told yet")
                    .isEmpty();
        }

        @Test
        @DisplayName("explicit deadline passed: the owner's inbox carries EXACTLY ONE entry for this approval across N polls")
        void elapsedDeadlineEscalatesToTheOwnerOnceAcrossManyPolls() throws Exception {
            Long item = createItem("WI238b past deadline", publicProjectId);
            Map<String, Object> payload = approvalPayloadOf("mount -o remount /data");
            payload.put(WorkItemCommentContract.QUESTION_DEADLINE_FIELD,
                    java.time.Instant.now().minus(1, java.time.temporal.ChronoUnit.HOURS).toString());
            Long request = postCommentReturnId(item, payload);

            authenticate(OWNER, ownerHumanId);
            JsonNode first = readInbox(ownerHumanId, "");
            List<JsonNode> escalations = streamOf(first, "escalation");
            assertThat(escalations)
                    .as("the passed deadline makes this the owner's problem too")
                    .hasSize(1);
            JsonNode entry = escalations.get(0);
            assertThat(entry.get("id").asLong())
                    .as("the entry references the specific approval — it IS that comment row")
                    .isEqualTo(request);
            assertThat(entry.get("kind").asText()).isEqualTo("approval_request");
            assertThat(entry.get("workItemId").asLong()).isEqualTo(item);
            assertThat(entry.get("payload").get("reason").asText())
                    .as("the reason the owner reads is the reason the agent wrote")
                    .isEqualTo("the runner cannot start VMs without it");

            // Idempotence, the 239 "once per episode" shape: the stream is derived and
            // the cursor advanced over the scanned row, so every later poll sees the
            // same position and the escalation cannot pile up. Three more polls, zero
            // further escalation entries.
            String cursor = first.get("nextCursor").asText();
            for (int poll = 2; poll <= 4; poll++) {
                JsonNode later = readInbox(ownerHumanId, "?cursor=" + cursor);
                assertThat(streamOf(later, "escalation"))
                        .as("poll %d must not repeat an escalation the cursor already passed", poll)
                        .isEmpty();
            }
        }

        @Test
        @DisplayName("a passed deadline changes NOTHING but who is told: status and comments byte-identical")
        void elapsedDeadlineNeverDecidesAndNeverRewrites() throws Exception {
            Long item = createItem("WI238b no auto-resolve", publicProjectId);
            Map<String, Object> payload = approvalPayloadOf("systemctl restart docker");
            payload.put(WorkItemCommentContract.QUESTION_DEADLINE_FIELD,
                    java.time.Instant.now().minus(2, java.time.temporal.ChronoUnit.HOURS).toString());
            Long request = postCommentReturnId(item, payload);

            String statusBefore = mockMvc.perform(get("/api/v1/work-items/" + item))
                    .andReturn().getResponse().getContentAsString();
            String commentsBefore = mockMvc.perform(get("/api/v1/work-items/" + item + "/comments"))
                    .andReturn().getResponse().getContentAsString();

            authenticate(OWNER, ownerHumanId);
            readInbox(ownerHumanId, ""); // the escalation fires

            String statusAfter = mockMvc.perform(get("/api/v1/work-items/" + item))
                    .andReturn().getResponse().getContentAsString();
            String commentsAfter = mockMvc.perform(get("/api/v1/work-items/" + item + "/comments"))
                    .andReturn().getResponse().getContentAsString();

            assertThat(statusAfter).isEqualTo(statusBefore);
            assertThat(commentsAfter).isEqualTo(commentsBefore);
            // And the request is still pending — an elapsed deadline flagged it, it did
            // not decide it. D-100 in one assertion.
            JsonNode approvalRow = objectMapper.readTree(commentsAfter);
            assertThat(approvalRow.toString())
                    .as("still pending after the deadline passed — no auto-resolve, ever")
                    .contains("\"approvalStatus\":\"pending\"");
        }

        @Test
        @DisplayName("per-project budget N is respected; a project without one waits the configured default")
        void budgetIsPerProjectAndTheDefaultIsSafe() throws Exception {
            projectEscalationPolicyRepository.save(ProjectEscalationPolicy.builder()
                    .projectId(publicProjectId)
                    .directorActorId(directorId)
                    .reservedCategories(ProjectEscalationPolicy.EMPTY_CATEGORIES)
                    .approvalEscalationMinutes(1)
                    .build());

            Long fastItem = createItem("WI238b budget 1 minute", publicProjectId);
            Long fastRequest = postCommentReturnId(fastItem, approvalPayloadOf("apt-get install qemu"));
            // Age the request past the project's 1-minute budget. created_at is written
            // by @PrePersist; the test moves it the way time would have.
            jdbcTemplate.update("UPDATE work_item_comments SET created_at = ? WHERE id = ?",
                    java.sql.Timestamp.from(java.time.Instant.now()
                            .minus(5, java.time.temporal.ChronoUnit.MINUTES)),
                    fastRequest);

            // A second project owned by the same user, no policy row: the configured
            // default (30 min) decides, and a request written now has not waited that.
            Long defaultProjectId = createProject("WI238b Default Budget", Project.VISIBILITY_PUBLIC, OWNER);
            Long slowItem = createItem("WI238b default budget", defaultProjectId);
            postCommentReturnId(slowItem, approvalPayloadOf("reboot -h now"));

            authenticate(OWNER, ownerHumanId);
            JsonNode ownerPage = readInbox(ownerHumanId, "");
            List<String> escalated = bodiesOf(streamOf(ownerPage, "escalation"));
            assertThat(escalated)
                    .as("the 1-minute project escalated; the default-budget project has not waited 30 minutes")
                    .containsExactly("apt-get install qemu");
        }

        /** The six required fields of WIKI4AI-240; the command varies so bodies can tell requests apart. */
        private Map<String, Object> approvalPayloadOf(String command) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("host", "alpha2");
            payload.put("command", command);
            payload.put("reason", "the runner cannot start VMs without it");
            payload.put("risk", "low: module load only");
            payload.put("rollback", "rmmod kvm");
            payload.put("verification", "ls /dev/kvm exists");
            return payload;
        }

        /** postComment through the API, body = command so escalation bodies name the request. */
        private Long postCommentReturnId(Long itemId, Map<String, Object> payload) throws Exception {
            String json = mockMvc.perform(org.springframework.test.web.servlet.request
                            .MockMvcRequestBuilders.post("/api/v1/work-items/" + itemId + "/comments")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "kind", WorkItemCommentContract.KIND_APPROVAL_REQUEST,
                                    "body", String.valueOf(payload.get("command")),
                                    "payload", payload))))
                    .andReturn().getResponse().getContentAsString();
            return objectMapper.readTree(json).get("id").asLong();
        }
    }
}
