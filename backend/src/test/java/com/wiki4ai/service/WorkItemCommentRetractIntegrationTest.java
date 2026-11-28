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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for WIKI4AI-217: retracting an accidentally written comment
 * while keeping the audit — against the real H2 database, the real
 * {@link WorkItemCommentService}, the real
 * {@link com.wiki4ai.controller.WorkItemCommentController}, the real
 * {@link ActorInboxService} and the real {@link RequestActorResolver}.
 *
 * <h2>The design these tests pin down</h2>
 * A comment is immutable (WIKI4AI-148: four enforcement layers). A retraction is
 * therefore <b>another comment</b> — an append-only {@code note} carrying the payload
 * key {@code retracts_comment_id}, the same convention WIKI4AI-243 established for
 * {@code supersedes_comment_id} — and the read derives the added fields
 * {@code retracted} / {@code retractedBy} / {@code retractionReason} on the target.
 * Nothing updates or deletes a comment row here, and these tests would fail the
 * moment somebody added a real UPDATE or DELETE path: the entity's {@code @PreUpdate}
 * and the repository's refusals still stand.
 *
 * <h2>The card's two acceptance conditions</h2>
 * <ul>
 *   <li>{@link Acceptance#retractedCommentIsAbsentFromInboxPoll} — a retracted
 *   comment is not in the next {@code inbox_poll}.</li>
 *   <li>{@link Acceptance#getReturnsRetractedTrueWithReason} — the comments GET
 *   returns it with {@code retracted: true} and the reason.</li>
 * </ul>
 *
 * <h2>The backward-compatibility proofs (D-85, the card's hardest rule)</h2>
 * <ul>
 *   <li>{@link BackwardCompatibility#plainReadHasNoRetractionFields} — a GET over
 *   plain comments carries none of the three new keys (NON_NULL inclusion).</li>
 *   <li>{@link BackwardCompatibility#inboxResponseShapeIsUnchanged} — the inbox
 *   response keeps exactly its four top-level keys; the exclusion is behavior, not
 *   a format change.</li>
 * </ul>
 *
 * <h2>The mutation gate (the card demands it)</h2>
 * Four named tests are the mutation targets, and the evidence file records the runs:
 * <ul>
 *   <li>inbox exclusion removed → {@link Acceptance#retractedCommentIsAbsentFromInboxPoll}</li>
 *   <li>ownership check removed → {@link Permissions#strangerWorkerCannotRetractForeignComment}</li>
 *   <li>{@code retracted} field not set → {@link Acceptance#getReturnsRetractedTrueWithReason}</li>
 *   <li>retract erasing/rewriting the target's text → {@link Audit#retractedCommentKeepsItsOriginalBody}</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-217: retract of a work item comment with audit kept")
class WorkItemCommentRetractIntegrationTest {

    private static final String OWNER = "w217_owner";
    private static final String STRANGER = "w217_stranger";
    private static final String ADMIN = "w217_admin";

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

    private Long ownerActorId;
    private Long strangerActorId;
    private Long adminActorId;
    private Long publicProjectId;

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveUser(ADMIN, Role.ADMIN);

        ownerActorId = saveActor("w217-agent", OWNER).getId();
        strangerActorId = saveActor("w217-stranger-agent", STRANGER).getId();
        adminActorId = saveActor("w217-admin-agent", ADMIN).getId();

        publicProjectId = projectService.createProject(
                ProjectCreateDTO.builder().name("W217 Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), OWNER).getId();
        // The stranger is a worker here: the 403 on a foreign comment is about WHO
        // WROTE the target, not about project access.
        addProjectActor(publicProjectId, strangerActorId, ProjectActor.ROLE_WORKER);
        addProjectActor(publicProjectId, adminActorId, ProjectActor.ROLE_WORKER);

        authenticate(OWNER, ownerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children before parents, same order as the supersede IT. */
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

    // ── Fixtures (same shapes as the supersede IT) ────────────────────────────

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
        authenticate(username, actorId, List.of("read", "write"));
    }

    /**
     * WIKI4AI-141: the ADMIN-role branch of this gate now requires a human session or
     * the full {@code admin} scope. The test keeps the agent-bound shape — the audit
     * trail names the acting agent — and carries the scope that replaced the inherited role.
     */
    private void authenticate(String username, Long actorId, List<String> scopes) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L,
                userRepository.findByUsername(username).orElseThrow().getId(), actorId,
                scopes));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Long createItem() throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", publicProjectId);
        body.put("title", "W217 item");
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    private Long postComment(Long itemId, String kind, String text) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("body", text);
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    /** POST .../retract; returns the parsed JSON of whatever status came back. */
    private JsonNode retractJson(Long itemId, Long commentId, Map<String, Object> body) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments/"
                        + commentId + "/retract")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
        lastStatus = result.getResponse().getStatus();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private int lastStatus;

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

    private JsonNode inbox(Long actorId, String cursor) throws Exception {
        String url = "/api/v1/actors/" + actorId + "/inbox"
                + (cursor == null ? "" : "?cursor=" + java.net.URLEncoder.encode(cursor, StandardCharsets.UTF_8));
        MvcResult result = mockMvc.perform(get(url))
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

    // ── The card's acceptance ─────────────────────────────────────────────────

    @Nested
    @DisplayName("AC of the card")
    class Acceptance {

        @Test
        @DisplayName("a retracted comment is not in the next inbox_poll")
        void retractedCommentIsAbsentFromInboxPoll() throws Exception {
            Long itemId = createItem();
            long accidental = postComment(itemId, "note", "watchdog write test");

            // Before the retraction the comment IS in the owner's inbox — the stream
            // is what the card complains reads the accidental comment.
            assertThat(inboxHasComment(inbox(ownerActorId, null), accidental)).isTrue();

            JsonNode view = retractJson(itemId, accidental, Map.of("reason", "written by mistake"));
            assertThat(lastStatus).isEqualTo(200);

            // The next poll — a fresh read from position 0 — no longer carries it.
            JsonNode after = inbox(ownerActorId, null);
            assertThat(inboxHasComment(after, accidental))
                    .as("the card: 'stiahnutý komentár nie je v ďalšom inbox_poll'")
                    .isFalse();

            // The retraction comment itself stays: it is the audit of the act.
            long retractionId = view.get("retractedBy").asLong();
            assertThat(inboxHasComment(after, retractionId)).isTrue();
        }

        @Test
        @DisplayName("GET comments returns the comment with retracted: true and the reason")
        void getReturnsRetractedTrueWithReason() throws Exception {
            Long itemId = createItem();
            long target = postComment(itemId, "note", "accidental text");
            JsonNode view = retractJson(itemId, target, Map.of("reason", "posted to the wrong item"));
            assertThat(lastStatus).isEqualTo(200);

            JsonNode node = commentNode(itemId, target);
            assertThat(node).isNotNull();
            assertThat(node.get("retracted").asBoolean()).isTrue();
            assertThat(node.get("retractionReason").asText()).isEqualTo("posted to the wrong item");
            assertThat(node.get("retractedBy").asLong())
                    .isEqualTo(view.get("retractedBy").asLong());
        }
    }

    // ── The cursor is untouched ───────────────────────────────────────────────

    @Nested
    @DisplayName("the cursor never drifts and never skips")
    class Cursor {

        @Test
        @DisplayName("a retraction advances the cursor over the scanned rows, not over the kept ones")
        void cursorAdvancesOverScannedRows() throws Exception {
            Long itemId = createItem();
            long accidental = postComment(itemId, "note", "accidental");
            long kept = postComment(itemId, "note", "kept");
            JsonNode view = retractJson(itemId, accidental, Map.of("reason", "mistake"));
            long retractionId = view.get("retractedBy").asLong();

            JsonNode first = inbox(ownerActorId, null);
            assertThat(inboxHasComment(first, accidental)).isFalse();
            assertThat(inboxHasComment(first, kept)).isTrue();
            assertThat(inboxHasComment(first, retractionId)).isTrue();

            // The comment position must be past the retracted row: re-polling with
            // that cursor must not re-read it, and must not rewind either.
            String cursor = first.get("nextCursor").asText();
            JsonNode second = inbox(ownerActorId, cursor);
            assertThat(inboxHasComment(second, accidental)).isFalse();
            assertThat(inboxHasComment(second, kept)).isFalse();
            assertThat(inboxHasComment(second, retractionId)).isFalse();

            // Decoded position: the highest comment id SCANNED (the retraction row),
            // not the highest kept.
            String decoded = new String(java.util.Base64.getUrlDecoder().decode(cursor),
                    StandardCharsets.UTF_8);
            long commentPosition = Long.parseLong(decoded.replaceAll(
                    ".*comment:(\\d+).*", "$1"));
            assertThat(commentPosition)
                    .as("the cursor advances over scanned rows so a retraction cannot"
                            + " make the next poll re-read or skip anything")
                    .isGreaterThanOrEqualTo(retractionId);
        }
    }

    // ── Permissions ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("author or ADMIN only")
    class Permissions {

        @Test
        @DisplayName("a worker who did not write the comment cannot retract it: 403 (mutation target)")
        void strangerWorkerCannotRetractForeignComment() throws Exception {
            Long itemId = createItem();
            long target = postComment(itemId, "note", "owner's comment");

            authenticate(STRANGER, strangerActorId);
            JsonNode answer = retractJson(itemId, target, Map.of("reason", "not mine to retract"));
            assertThat(lastStatus)
                    .as("the stranger may write comments here, so the 403 is about authorship")
                    .isEqualTo(403);

            // And the comment is untouched: still not retracted.
            authenticate(OWNER, ownerActorId);
            assertThat(commentNode(itemId, target).has("retracted")).isFalse();
        }

        @Test
        @DisplayName("an ADMIN user may retract a foreign comment")
        void adminCanRetractForeignComment() throws Exception {
            Long itemId = createItem();
            long target = postComment(itemId, "note", "owner's comment");

            authenticate(ADMIN, adminActorId, List.of("read", "write", "admin"));
            JsonNode view = retractJson(itemId, target, Map.of("reason", "cleanup by admin"));
            assertThat(lastStatus).isEqualTo(200);
            assertThat(view.get("retracted").asBoolean()).isTrue();
        }

        @Test
        @DisplayName("a credential that names no actor is 403")
        void credentialWithoutActorIs403() throws Exception {
            Long itemId = createItem();
            long target = postComment(itemId, "note", "owner's comment");

            // No actor in the details and no kind='human' actor for this user:
            // attribution resolves to null, exactly like a legacy JWT.
            authenticate(STRANGER, null);
            retractJson(itemId, target, Map.of("reason", "x"));
            assertThat(lastStatus).isEqualTo(403);
        }

        @Test
        @DisplayName("an unknown comment id is 404")
        void unknownCommentIs404() throws Exception {
            Long itemId = createItem();
            retractJson(itemId, 999999L, Map.of("reason", "ghost"));
            assertThat(lastStatus).isEqualTo(404);
        }

        @Test
        @DisplayName("a comment of another item cannot be retracted through this item's path: 404")
        void commentOfAnotherItemIs404() throws Exception {
            Long itemA = createItem();
            Long itemB = createItem();
            long target = postComment(itemA, "note", "comment on A");

            retractJson(itemB, target, Map.of("reason", "wrong path"));
            assertThat(lastStatus).isEqualTo(404);
            assertThat(commentNode(itemA, target).has("retracted")).isFalse();
        }

        @Test
        @DisplayName("a missing or blank reason is 400")
        void blankReasonIs400() throws Exception {
            Long itemId = createItem();
            long target = postComment(itemId, "note", "text");

            retractJson(itemId, target, Map.of("reason", "   "));
            assertThat(lastStatus).isEqualTo(400);
            retractJson(itemId, target, Map.of());
            assertThat(lastStatus).isEqualTo(400);
            assertThat(commentNode(itemId, target).has("retracted")).isFalse();
        }
    }

    // ── Idempotency ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("retracting twice is a retry, not a second statement")
    class Idempotency {

        @Test
        @DisplayName("a second retract returns the same view and appends no audit row")
        void secondRetractAddsNoAuditRow() throws Exception {
            Long itemId = createItem();
            long target = postComment(itemId, "note", "accidental");

            JsonNode first = retractJson(itemId, target, Map.of("reason", "mistake"));
            assertThat(lastStatus).isEqualTo(200);
            long retractionId = first.get("retractedBy").asLong();
            int rowsAfterFirst = commentRows(itemId);

            JsonNode second = retractJson(itemId, target, Map.of("reason", "still a mistake"));
            assertThat(lastStatus).isEqualTo(200);
            assertThat(second.get("retracted").asBoolean()).isTrue();
            assertThat(second.get("retractedBy").asLong())
                    .as("the same retraction, not a new one")
                    .isEqualTo(retractionId);
            assertThat(commentRows(itemId))
                    .as("no duplicate audit row")
                    .isEqualTo(rowsAfterFirst);
        }

        private int commentRows(Long itemId) {
            return workItemCommentRepository
                    .findByWorkItemIdOrderByCreatedAtAscIdAsc(itemId).size();
        }
    }

    // ── The key is not caller-writable ────────────────────────────────────────

    @Nested
    @DisplayName("retracts_comment_id is written only by the retract endpoint")
    class KeyIsGuarded {

        @Test
        @DisplayName("a hand-written retracts_comment_id in a comment payload is 422")
        void createWithHandwrittenRetractsKeyIs422() throws Exception {
            Long itemId = createItem();
            long victim = postComment(itemId, "note", "somebody else's comment");

            Map<String, Object> body = new HashMap<>();
            body.put("kind", "note");
            body.put("body", "sneaky retraction");
            body.put("payload", Map.of(WorkItemCommentService.RETRACTS_FIELD, victim));

            MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andReturn();
            assertThat(result.getResponse().getStatus())
                    .as("the request was understood; the payload smuggles a key only"
                            + " the retract door may write")
                    .isEqualTo(422);
            assertThat(commentNode(itemId, victim).has("retracted")).isFalse();
        }
    }

    // ── The audit survives ────────────────────────────────────────────────────

    @Nested
    @DisplayName("the audit is kept")
    class Audit {

        @Test
        @DisplayName("the retracted comment keeps its row and its original body (mutation target)")
        void retractedCommentKeepsItsOriginalBody() throws Exception {
            Long itemId = createItem();
            long target = postComment(itemId, "note", "the original accidental text");
            retractJson(itemId, target, Map.of("reason", "mistake"));

            JsonNode node = commentNode(itemId, target);
            assertThat(node).isNotNull();
            assertThat(node.get("body").asText())
                    .as("retract marks a comment withdrawn; it never rewrites or erases it")
                    .isEqualTo("the original accidental text");
            assertThat(node.get("kind").asText()).isEqualTo("note");
            assertThat(node.get("authorActorId").asLong()).isEqualTo(ownerActorId);

            Integer rows = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM work_item_comments WHERE id = ?",
                    Integer.class, target);
            assertThat(rows).isEqualTo(1);
        }

        @Test
        @DisplayName("the retraction comment is an ordinary note carrying the key and the reason")
        void retractionCommentIsAnOrdinaryAppendOnlyNote() throws Exception {
            Long itemId = createItem();
            long target = postComment(itemId, "note", "accidental");
            JsonNode view = retractJson(itemId, target, Map.of("reason", "wrong item"));
            long retractionId = view.get("retractedBy").asLong();

            JsonNode retraction = commentNode(itemId, retractionId);
            assertThat(retraction).isNotNull();
            assertThat(retraction.get("kind").asText()).isEqualTo("note");
            assertThat(retraction.get("payload").get(WorkItemCommentService.RETRACTS_FIELD).asLong())
                    .isEqualTo(target);
            assertThat(retraction.get("payload").get("reason").asText()).isEqualTo("wrong item");
            assertThat(retraction.has("retracted")).isFalse();
        }
    }

    // ── D-85: nothing existing changed ────────────────────────────────────────

    @Nested
    @DisplayName("backward compatibility (D-85)")
    class BackwardCompatibility {

        @Test
        @DisplayName("a plain comment read carries none of the three new keys")
        void plainReadHasNoRetractionFields() throws Exception {
            Long itemId = createItem();
            long plain = postComment(itemId, "note", "plain comment");

            JsonNode node = commentNode(itemId, plain);
            assertThat(node.has("retracted")).isFalse();
            assertThat(node.has("retractedBy")).isFalse();
            assertThat(node.has("retractionReason")).isFalse();
        }

        @Test
        @DisplayName("the inbox response keeps exactly its existing top-level keys")
        void inboxResponseShapeIsUnchanged() throws Exception {
            Long itemId = createItem();
            long target = postComment(itemId, "note", "accidental");
            retractJson(itemId, target, Map.of("reason", "mistake"));

            JsonNode page = inbox(ownerActorId, null);
            java.util.List<String> keys = new java.util.ArrayList<>();
            page.fieldNames().forEachRemaining(keys::add);
            java.util.Collections.sort(keys);
            assertThat(keys).containsExactly("items", "limit", "nextCursor", "totalElements");
        }
    }
}
