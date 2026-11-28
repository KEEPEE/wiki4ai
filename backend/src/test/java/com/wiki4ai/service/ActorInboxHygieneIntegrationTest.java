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
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
import com.wiki4ai.repository.WorkItemRepository;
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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-245: inbox hygiene — expired and superseded rows are not returned, a
 * {@code resets_queue} directive silences its own author's older messages, the page
 * opens with directives, and {@code mark-seen} acknowledges a whole pause in one call.
 *
 * <h2>The acceptance criterion these tests are written against</h2>
 * "An agent after a long pause sees only what still counts, and reaches the current task
 * in one call." Every test below asks that of one {@code GET .../inbox}, not of a helper:
 * the filtering is the behaviour of the default read, with no parameter to opt into.
 *
 * <h2>What this class is not</h2>
 * Not the cursor test ({@code ActorInboxCursorIntegrationTest}) and not the stream/access/
 * limit test ({@code ActorInboxIntegrationTest}). Those stay green unchanged, and the two
 * guards they carry — the response's four top-level keys, and the constant statement count
 * — are the reason the new counts here are asserted as <b>absent</b> when nothing was
 * hidden and the hygiene pass here is asserted to cost no extra query.
 *
 * <h2>Rule 5b</h2>
 * {@link #cleanState()} in {@code @BeforeEach} and {@code @AfterEach}, children before
 * parents, with native DELETEs for the two append-only tables — the same fixture the two
 * inbox classes use. No {@code @DirtiesContext}.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-245: expired, superseded and reset inbox rows; bulk mark-seen")
class ActorInboxHygieneIntegrationTest {

    private static final String OWNER = "w245_owner";
    private static final String DIRECTOR = "w245_director";
    private static final String ADMIN = "w245_admin";

    private static final String AGENT_HANDLE = "w245-agent";
    private static final String DIRECTOR_HANDLE = "w245-director";

    /** Far past and far future: an expiry is either already gone or not yet due. */
    private static final String PAST = "2000-01-01T00:00:00Z";
    private static final String FUTURE = "2999-01-01T00:00:00Z";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ActorInboxService actorInboxService;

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

    private Long agentActorId;
    private Long directorActorId;
    private Long publicProjectId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(DIRECTOR, Role.USER);
        saveUser(ADMIN, Role.ADMIN);

        agentActorId = saveActor(AGENT_HANDLE, OWNER).getId();
        directorActorId = saveActor(DIRECTOR_HANDLE, DIRECTOR).getId();

        publicProjectId = projectService.createProject(
                ProjectCreateDTO.builder().name("W245 Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), OWNER).getId();
        // The director is a worker in the same project: its comments on the agent's items
        // are comments the agent may read, which is what puts them in the agent's inbox.
        addProjectActor(publicProjectId, agentActorId, ProjectActor.ROLE_WORKER);
        addProjectActor(publicProjectId, directorActorId, ProjectActor.ROLE_WORKER);

        authenticate(OWNER, agentActorId);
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
        for (String username : List.of(OWNER, DIRECTOR, ADMIN)) {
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

    /** An item of the agent's own, so every comment on it is in the agent's inbox. */
    private Long createItem(String title) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", publicProjectId);
        body.put("title", title);
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    /** Post as the agent and return the id of the stored comment. */
    private long postComment(Long itemId, String kind, String text, Map<String, Object> payload)
            throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(commentBody(kind, text, payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    /** Post as the director — the other author, which is what makes the reset rule testable. */
    private long postCommentAsDirector(Long itemId, String kind, String text, Map<String, Object> payload)
            throws Exception {
        authenticate(DIRECTOR, directorActorId);
        try {
            return postComment(itemId, kind, text, payload);
        } finally {
            authenticate(OWNER, agentActorId);
        }
    }

    private String commentBody(String kind, String text, Map<String, Object> payload) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("body", text);
        if (payload != null) {
            body.put("payload", payload);
        }
        return objectMapper.writeValueAsString(body);
    }

    private JsonNode readInbox() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/inbox"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    /** The bodies of the comment and mention streams, in the order the response carried them. */
    private List<String> bodies(JsonNode inbox) {
        List<String> bodies = new ArrayList<>();
        inbox.get("items").forEach(node -> {
            String stream = node.get("stream").asText();
            if ("comment".equals(stream) || "mention".equals(stream)) {
                bodies.add(node.get("body").asText());
            }
        });
        return bodies;
    }

    private Long marker() {
        return actorRepository.findById(agentActorId).orElseThrow().getLastSeenEventId();
    }

    // ── expires_at ────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("expires_at: a message that ran out is not in the inbox")
    class Expired {

        @Test
        @DisplayName("an expired row is gone, a live one stays, and the page says how many it hid")
        void expiredRowIsAbsentAndCounted() throws Exception {
            Long item = createItem("W245 expiry");
            postComment(item, "note", "estimate stands until Friday", Map.of("expires_at", PAST));
            postComment(item, "note", "the current estimate", Map.of("expires_at", FUTURE));

            JsonNode inbox = readInbox();

            assertThat(bodies(inbox)).containsExactly("the current estimate");
            assertThat(inbox.get("expiredCount").asInt()).isEqualTo(1);
            assertThat(inbox.get("totalElements").asInt())
                    .as("totalElements still counts what is shown, not what was read")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("a page that hides nothing carries neither count — the shape of WIKI4AI-152")
        void nothingHiddenMeansNoNewKeys() throws Exception {
            Long item = createItem("W245 nothing hidden");
            postComment(item, "note", "plain note", null);

            JsonNode inbox = readInbox();

            List<String> keys = new ArrayList<>();
            inbox.fieldNames().forEachRemaining(keys::add);
            assertThat(keys).containsExactlyInAnyOrder("items", "limit", "nextCursor", "totalElements");
        }
    }

    // ── supersedes ────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("supersedes: the replacing message is shown, the replaced one is not")
    class Superseded {

        @Test
        @DisplayName("the superseded row disappears and the superseding one is returned")
        void supersededRowIsAbsentAndCounted() throws Exception {
            Long item = createItem("W245 supersede");
            long old = postComment(item, "note", "the estimate is 3 days", null);
            postComment(item, "note", "correction: the estimate is 5 days",
                    Map.of("supersedes", List.of(old)));

            JsonNode inbox = readInbox();

            assertThat(bodies(inbox))
                    .as("the card: 'nahradena polozka sa nevrati'")
                    .containsExactly("correction: the estimate is 5 days");
            assertThat(inbox.get("supersededCount").asInt()).isEqualTo(1);
        }

        @Test
        @DisplayName("a comment that supersedes nothing is unaffected — absence means still valid")
        void noKeyMeansStillValid() throws Exception {
            Long item = createItem("W245 no key");
            postComment(item, "note", "oldest, and still true", null);
            postComment(item, "note", "newest", null);

            assertThat(bodies(readInbox())).containsExactly("oldest, and still true", "newest");
        }

        @Test
        @DisplayName("the older WIKI4AI-243 key supersedes_comment_id gets the same hygiene")
        void legacySingleKeyIsHonouredByTheInbox() throws Exception {
            // Two keys name one concept. An author who wrote the key that existed before
            // this card is owed the same inbox: the row they replaced is gone and counted,
            // exactly as for the array form above.
            Long item = createItem("W245 legacy supersede");
            long old = postComment(item, "note", "the estimate is 3 days", null);
            postComment(item, "note", "correction: the estimate is 5 days",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, old));

            JsonNode inbox = readInbox();

            assertThat(bodies(inbox))
                    .as("WIKI4AI-243 is public API; the hygiene of 245 does not require"
                            + " an author to have switched keys")
                    .containsExactly("correction: the estimate is 5 days");
            assertThat(inbox.get("supersededCount").asInt())
                    .as("one hidden row, whichever key named it")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("both keys on one comment hide both targets, into one counter")
        void bothKeysOnTheSameCommentAreBothHonoured() throws Exception {
            Long item = createItem("W245 both keys");
            long namedByLegacy = postComment(item, "note", "replaced by the old key", null);
            long namedByArray = postComment(item, "note", "replaced by the array", null);
            postComment(item, "note", "the correction that names both",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, namedByLegacy,
                            "supersedes", List.of(namedByArray)));

            JsonNode inbox = readInbox();

            assertThat(bodies(inbox)).containsExactly("the correction that names both");
            assertThat(inbox.get("supersededCount").asInt()).isEqualTo(2);
        }
    }

    // ── resets_queue ──────────────────────────────────────────────────────────

    @Nested
    @DisplayName("resets_queue: a directive supersedes its own author's older messages")
    class Directive {

        @Test
        @DisplayName("older from the SAME author is hidden, older from another author is kept")
        void resetReachesOnlyItsOwnAuthorsPast() throws Exception {
            Long item = createItem("W245 reset");
            postComment(item, "note", "my own older note", null);
            postCommentAsDirector(item, "note", "the director's older note", null);
            postCommentAsDirector(item, "note", "new plan, ignore my earlier ones",
                    Map.of("resets_queue", true));

            JsonNode inbox = readInbox();

            assertThat(bodies(inbox))
                    .as("the reset is the director withdrawing the director's own statements;"
                            + " it does not reach across another author — and the directive"
                            + " itself leads the page, which is the ordering rule")
                    .containsExactly("new plan, ignore my earlier ones", "my own older note");
            assertThat(inbox.get("supersededCount").asInt()).isEqualTo(1);
        }

        @Test
        @DisplayName("the directive itself is never hidden by its own reset")
        void directiveSurvivesItsOwnReset() throws Exception {
            Long item = createItem("W245 directive kept");
            postCommentAsDirector(item, "note", "first instruction", null);
            postCommentAsDirector(item, "note", "second instruction",
                    Map.of("resets_queue", true));

            assertThat(bodies(readInbox())).containsExactly("second instruction");
        }
    }

    // ── ordering ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("order: directives, then questions, then the rest")
    class Ordering {

        @Test
        @DisplayName("one call opens with the directive, then the question, then the info")
        void directivesBeforeQuestionsBeforeInfo() throws Exception {
            Long item = createItem("W245 order");
            postComment(item, "note", "background information", null);
            postComment(item, "question", "which branch do I build on?",
                    Map.of("blocking", true, "deadline", FUTURE,
                            "default_if_no_answer", "build on main"));
            postCommentAsDirector(item, "note", "STOP: the plan changed",
                    Map.of("resets_queue", true));

            assertThat(bodies(readInbox()))
                    .as("the acceptance criterion: the current task is the first thing the"
                            + " agent reads, not the last of a month of notes")
                    .containsExactly("STOP: the plan changed", "which branch do I build on?",
                            "background information");
        }
    }

    // ── mark-seen with before ─────────────────────────────────────────────────

    @Nested
    @DisplayName("mark-seen: 'before' acknowledges a whole pause")
    class MarkSeenBefore {

        @Test
        @DisplayName("a timestamp acknowledges only the events written before that instant")
        void timestampAcknowledgesOnlyWhatPrecedesIt() throws Exception {
            createItem("W245 events one");
            createItem("W245 events two");

            List<WorkItemEvent> events = workItemEventRepository
                    .findByActorIdAndIdGreaterThanOrderByIdAsc(agentActorId, 0L, PageRequest.of(0, 50));
            assertThat(events).hasSizeGreaterThanOrEqualTo(2);
            WorkItemEvent newest = events.get(events.size() - 1);
            WorkItemEvent older = events.get(events.size() - 2);
            assertThat(newest.getCreatedAt()).isAfter(older.getCreatedAt());

            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"before\": \"" + newest.getCreatedAt() + "\"}"))
                    .andExpect(status().isNoContent());

            assertThat(marker())
                    .as("'before' is a window, not a synonym for 'everything': the event at the"
                            + " instant itself is not acknowledged")
                    .isEqualTo(older.getId());
            assertThat(actorInboxService.getUnseen(agentActorId, OWNER).getCount())
                    .as("the newest event is still unseen")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("a timestamp before every event moves nothing and is not an error")
        void timestampBeforeEverythingLeavesMarkerAlone() throws Exception {
            createItem("W245 events two");

            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"before\": \"" + PAST + "\"}"))
                    .andExpect(status().isNoContent());

            assertThat(marker())
                    .as("no event lies before that instant, so no position is invented")
                    .isNull();
            assertThat(actorInboxService.getUnseen(agentActorId, OWNER).getCount()).isPositive();
        }

        @Test
        @DisplayName("an inbox cursor is accepted and advances to the events it covered")
        void cursorFormMovesMarker() throws Exception {
            createItem("W245 events three");
            Long newest = actorInboxService.getUnseen(agentActorId, OWNER).getNewestEventId();
            String cursor = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ("item:0,comment:0,mention:0,released:" + newest + ",events:0")
                            .getBytes(StandardCharsets.UTF_8));

            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"before\": \"" + cursor + "\"}"))
                    .andExpect(status().isNoContent());

            assertThat(marker()).isEqualTo(newest);
        }

        @Test
        @DisplayName("eventId still works exactly as WIKI4AI-153, and wins over 'before'")
        void eventIdKeepsItsMeaningAndWins() throws Exception {
            // Three items, so the actor's newest event id is certainly above 1 whatever the
            // identity sequence of a fresh database started at.
            createItem("W245 events four");
            createItem("W245 events five");
            createItem("W245 events six");
            Long newest = actorInboxService.getUnseen(agentActorId, OWNER).getNewestEventId();
            assertThat(newest).isGreaterThan(1L);

            mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"eventId\": 1, \"before\": \"" + FUTURE + "\"}"))
                    .andExpect(status().isNoContent());

            assertThat(marker())
                    .as("documented precedence: eventId decides, 'before' is ignored")
                    .isEqualTo(1L);
            assertThat(actorInboxService.getUnseen(agentActorId, OWNER).getCount())
                    .as("and the marker is the ordinary WIKI4AI-153 marker: everything above it"
                            + " is still unseen")
                    .isPositive();
        }

        @Test
        @DisplayName("a 'before' that is neither a timestamp nor a cursor is 400 naming 'before'")
        void malformedBeforeIs400() throws Exception {
            createItem("W245 events five");

            String body = mockMvc.perform(post("/api/v1/actors/" + agentActorId + "/inbox/mark-seen")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"before\": \"yesterday\"}"))
                    .andExpect(status().isBadRequest())
                    .andReturn().getResponse().getContentAsString();

            assertThat(body).contains("before");
            assertThat(marker()).isNull();
        }
    }

    // ── validation at the write door ──────────────────────────────────────────

    @Nested
    @DisplayName("validation: a hygiene key whose value cannot be read is 400")
    class Validation {

        @Test
        @DisplayName("'expires_at': '2026-13-45' is 400 naming the key, not 500 and not 422")
        void malformedExpiresAtIs400() throws Exception {
            Long item = createItem("W245 bad expiry");

            String body = mockMvc.perform(post("/api/v1/work-items/" + item + "/comments")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(commentBody("note", "note with an impossible date",
                                    Map.of("expires_at", "2026-13-45"))))
                    .andExpect(status().isBadRequest())
                    .andReturn().getResponse().getContentAsString();

            assertThat(body).contains("expires_at");
            // WIKI4AI-248, additive: the key is also stated as a field entry, so a client
            // can read it without parsing prose.
            JsonNode fieldErrors = objectMapper.readTree(body).get("fieldErrors");
            assertThat(fieldErrors).isNotNull();
            assertThat(fieldErrors).hasSize(1);
            assertThat(fieldErrors.get(0).get("field").asText()).isEqualTo("expires_at");
            assertThat(fieldErrors.get(0).get("message").asText())
                    .contains("'expires_at' must be an ISO 8601 date or date-time");
            assertThat(workItemCommentRepository.findByWorkItemIdOrderByCreatedAtAscIdAsc(item))
                    .as("the comment is refused, not stored with an unreadable expiry")
                    .isEmpty();
        }

        @Test
        @DisplayName("'supersedes' must be an array of ids and 'resets_queue' a boolean")
        void malformedSupersedesAndResetsQueueAre400() throws Exception {
            Long item = createItem("W245 bad keys");

            for (Map<String, Object> payload : List.of(
                    Map.<String, Object>of("supersedes", "12"),
                    Map.<String, Object>of("supersedes", List.of("12")),
                    Map.<String, Object>of("resets_queue", "yes"))) {
                String body = mockMvc.perform(post("/api/v1/work-items/" + item + "/comments")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(commentBody("note", "malformed hygiene key", payload)))
                        .andExpect(status().isBadRequest())
                        .andReturn().getResponse().getContentAsString();
                assertThat(body).containsAnyOf("supersedes", "resets_queue");

                // WIKI4AI-248, additive: the entry names the payload key the client wrote,
                // not "payload" and not an internal name.
                String expectedField = payload.containsKey("supersedes") ? "supersedes" : "resets_queue";
                JsonNode entries = objectMapper.readTree(body).get("fieldErrors");
                assertThat(entries).isNotNull();
                assertThat(entries).hasSize(1);
                assertThat(entries.get(0).get("field").asText()).isEqualTo(expectedField);
            }
        }

        @Test
        @DisplayName("a well-formed key on a kind with no contract at all is accepted")
        void validKeysOnNoteAreAccepted() throws Exception {
            Long item = createItem("W245 valid keys");

            postComment(item, "note", "note that expires and resets",
                    Map.of("expires_at", FUTURE, "resets_queue", false, "supersedes", List.of()));

            assertThat(bodies(readInbox())).containsExactly("note that expires and resets");
        }

        @Test
        @DisplayName("'supersedes' naming a comment of ANOTHER work item is 422, like the 243 key")
        void foreignSupersedeTargetIs422() throws Exception {
            // The same rule the single-id key of WIKI4AI-243 enforces, through the same
            // method: the request was understood, so an id that belongs to another item's
            // discussion is a payload that cannot be satisfied (422) — not a malformed
            // request (400, which is what a malformed ARRAY is) and not silence.
            Long itemA = createItem("W245 foreign target");
            Long itemB = createItem("W245 foreign source");
            long commentOnB = postComment(itemB, "note", "a comment of another item", null);

            String body = mockMvc.perform(post("/api/v1/work-items/" + itemA + "/comments")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(commentBody("note", "nahrádzam z iného itemu",
                                    Map.of("supersedes", List.of(commentOnB)))))
                    .andExpect(status().isUnprocessableEntity())
                    .andReturn().getResponse().getContentAsString();

            assertThat(body).contains("supersedes");
            assertThat(workItemCommentRepository.findByWorkItemIdOrderByCreatedAtAscIdAsc(itemA))
                    .as("the comment is refused, not stored with a link to nothing")
                    .isEmpty();
        }

        @Test
        @DisplayName("'supersedes' naming no comment at all is 422, not 400")
        void unknownSupersedeTargetIs422() throws Exception {
            Long item = createItem("W245 unknown target");

            String body = mockMvc.perform(post("/api/v1/work-items/" + item + "/comments")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(commentBody("note", "nahrádzam niečo, čo nie je",
                                    Map.of("supersedes", List.of(999999)))))
                    .andExpect(status().isUnprocessableEntity())
                    .andReturn().getResponse().getContentAsString();

            assertThat(body).contains("supersedes");
            assertThat(workItemCommentRepository.findByWorkItemIdOrderByCreatedAtAscIdAsc(item))
                    .isEmpty();
        }
    }
}
