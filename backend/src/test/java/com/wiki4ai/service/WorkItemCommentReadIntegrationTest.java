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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for WIKI4AI-248, second half: reading ONE comment by id —
 * {@code GET /api/v1/work-items/{id}/comments/{commentId}} — against the real H2
 * database, the real {@link WorkItemCommentService}, the real
 * {@link com.wiki4ai.controller.WorkItemCommentController} and the real
 * {@link RequestActorResolver}.
 *
 * <h2>What this endpoint is FOR, stated as an assertion and not as a slogan</h2>
 * The card's acceptance is that an agent reads a whole comment in one call without an
 * external script. It is NOT that bodies were being truncated — they were not: the list
 * endpoint returns a 3 000-character body whole, and so do the inbox streams. So the
 * test that matters here is not "is the text long enough", it is:
 * <ul>
 *   <li>{@link Acceptance#wholeBodyAndWholePayloadComeBackUnshortened} — nothing is
 *   shortened on this path either (a 5 000-character body and a multi-key payload come
 *   back complete, because a read that silently clipped would be worse than no read);</li>
 *   <li>{@link Acceptance#singleReadIsTheSameJsonAsTheListEntry} — the response is the
 *   SAME DTO as a list entry, field for field. Two shapes of one resource is the failure
 *   mode the card names, and comparing the two JSON documents is the only assertion
 *   that catches it.</li>
 * </ul>
 *
 * <h2>The 404 must not be an oracle</h2>
 * {@link Ownership#commentOfAnotherWorkItemIsTheSameAnswerAsNoCommentAtAll} pins the one
 * sentence shared by "no such comment" and "such a comment, on another item". A
 * distinguishable answer would let any caller walk ids and learn which ones exist inside
 * discussions it may not read — the same reason a foreign private item is 404 and not
 * 403 everywhere in this API.
 *
 * <h2>Access is the list's access, measured rather than declared</h2>
 * {@link Ownership#invisibleProjectAnswersExactlyLikeTheList} does not restate the rule;
 * it calls the list and the single read in the same test and asserts they agree — 404 on
 * a foreign private project, 403 on a foreign public one. If a later change tightens or
 * loosens one of the two reads, this test goes red on the disagreement rather than
 * quietly agreeing with whichever side it happened to assert.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-248: read one work item comment by id")
class WorkItemCommentReadIntegrationTest {

    private static final String OWNER = "w248_owner";
    private static final String STRANGER = "w248_stranger";
    private static final String ADMIN = "w248_admin";

    /** Longer than anything the list was measured on, so a clip cannot hide in the middle. */
    private static final int BODY_LENGTH = 5_000;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemRepository workItemRepository;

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
    private Long publicProjectId;
    private Long strangerPublicProjectId;
    private Long privateProjectId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveUser(ADMIN, Role.ADMIN);

        ownerActorId = saveActor("w248-agent", OWNER).getId();
        strangerActorId = saveActor("w248-stranger-agent", STRANGER).getId();

        publicProjectId = createProject("W248 Public", Project.VISIBILITY_PUBLIC, OWNER);
        strangerPublicProjectId = createProject("W248 Stranger Public",
                Project.VISIBILITY_PUBLIC, STRANGER);
        privateProjectId = createProject("W248 Private", Project.VISIBILITY_PRIVATE, STRANGER);

        authenticate(OWNER, ownerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children before parents, same order as the retract and supersede ITs. */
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

    // ── Fixtures (same shapes as the retract IT) ──────────────────────────────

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

    /** The shape JwtAuthenticationFilter produces for a w4a_ token bound to an actor. */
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
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    /** POST a comment with an optional payload; returns its id. */
    private Long postComment(Long itemId, String kind, String text,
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
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    /** GET one comment; the parsed JSON of whatever status came back, plus that status. */
    private JsonNode getCommentJson(Long itemId, Long commentId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments/"
                        + commentId))
                .andReturn();
        lastStatus = result.getResponse().getStatus();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private int lastStatus;

    private JsonNode listJson(Long itemId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments"))
                .andReturn();
        lastListStatus = result.getResponse().getStatus();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private int lastListStatus;

    private JsonNode listEntry(Long itemId, Long commentId) throws Exception {
        JsonNode content = listJson(itemId).get("content");
        if (content == null) {
            return null;
        }
        for (JsonNode node : content) {
            if (node.get("id").asLong() == commentId) {
                return node;
            }
        }
        return null;
    }

    // ── AC of the card ────────────────────────────────────────────────────────

    @Nested
    @DisplayName("AC: one call reads the whole comment")
    class Acceptance {

        @Test
        @DisplayName("a 5 000-character body and a whole payload come back unshortened")
        void wholeBodyAndWholePayloadComeBackUnshortened() throws Exception {
            Long itemId = createItem("W248 long comment", publicProjectId);

            StringBuilder longBody = new StringBuilder(BODY_LENGTH);
            for (int i = 0; i < BODY_LENGTH; i++) {
                longBody.append((char) ('a' + (i % 26)));
            }
            String text = longBody.toString();

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("what", "a decision spanning " + BODY_LENGTH + " characters");
            payload.put("why", text);
            payload.put("artifacts", List.of("ci/compat/openapi.json", "docs/openapi/coordination-api.json"));
            payload.put("needs_human", Boolean.TRUE);

            Long commentId = postComment(itemId, "note", text, payload);

            JsonNode dto = getCommentJson(itemId, commentId);
            assertThat(lastStatus).isEqualTo(200);

            assertThat(dto.get("id").asLong()).isEqualTo(commentId);
            assertThat(dto.get("workItemId").asLong()).isEqualTo(itemId);
            assertThat(dto.get("kind").asText()).isEqualTo("note");

            String returned = dto.get("body").asText();
            assertThat(returned)
                    .as("the card: the agent reads the WHOLE comment in one call")
                    .hasSize(BODY_LENGTH)
                    .isEqualTo(text);

            JsonNode returnedPayload = dto.get("payload");
            assertThat(returnedPayload).isNotNull();
            assertThat(returnedPayload.get("why").asText())
                    .as("payload is not clipped either — it is the other half of the comment")
                    .hasSize(BODY_LENGTH)
                    .isEqualTo(text);
            assertThat(returnedPayload.get("artifacts").isArray()).isTrue();
            assertThat(returnedPayload.get("artifacts")).hasSize(2);
            assertThat(returnedPayload.get("needs_human").asBoolean()).isTrue();
        }

        @Test
        @DisplayName("the single read is field-for-field the list entry — one DTO, not two")
        void singleReadIsTheSameJsonAsTheListEntry() throws Exception {
            Long itemId = createItem("W248 same DTO", publicProjectId);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("blocking", "the compat gate");
            payload.put("needs_human", Boolean.FALSE);
            Long commentId = postComment(itemId, "blocker", "blocked on the gate", payload);

            JsonNode single = getCommentJson(itemId, commentId);
            assertThat(lastStatus).isEqualTo(200);
            JsonNode entry = listEntry(itemId, commentId);
            assertThat(entry).isNotNull();

            // Deep equality of the two JSON documents: same fields, same values, same
            // absences. A second, narrower DTO for this endpoint fails here.
            assertThat(single).isEqualTo(entry);
        }

        @Test
        @DisplayName("derived fields ride the single read exactly as they ride the list")
        void derivedFieldsArePresentOnTheSingleRead() throws Exception {
            Long itemId = createItem("W248 derived", publicProjectId);
            Long target = postComment(itemId, "note", "first statement", null);

            // Through the door that writes the retraction key (WIKI4AI-217): a hand-written
            // 'retracts_comment_id' is 422 by design, so the retract endpoint is the fixture.
            mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments/" + target + "/retract")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("reason", "written by mistake"))))
                    .andExpect(status().isOk());

            JsonNode single = getCommentJson(itemId, target);
            assertThat(lastStatus).isEqualTo(200);
            assertThat(single.get("retracted").asBoolean()).isTrue();
            assertThat(single.get("retractionReason").asText()).isEqualTo("written by mistake");

            JsonNode entry = listEntry(itemId, target);
            assertThat(single).isEqualTo(entry);
        }
    }

    // ── The 404 is not an id oracle ───────────────────────────────────────────

    @Nested
    @DisplayName("a comment of another item is the same 404 as no comment")
    class ForeignComment {

        @Test
        @DisplayName("same status AND the same sentence as a comment that does not exist")
        void commentOfAnotherWorkItemIsTheSameAnswerAsNoCommentAtAll() throws Exception {
            Long itemA = createItem("W248 item A", publicProjectId);
            Long itemB = createItem("W248 item B", publicProjectId);
            Long commentOnB = postComment(itemB, "note", "belongs to B", null);

            // Sanity: the comment IS readable through its own item.
            assertThat(getCommentJson(itemB, commentOnB).get("id").asLong()).isEqualTo(commentOnB);
            assertThat(lastStatus).isEqualTo(200);

            JsonNode foreign = getCommentJson(itemA, commentOnB);
            int foreignStatus = lastStatus;
            JsonNode missing = getCommentJson(itemA, 999_999L);
            int missingStatus = lastStatus;

            assertThat(foreignStatus).as("a comment of another item is 404").isEqualTo(404);
            assertThat(missingStatus).as("a comment that does not exist is 404").isEqualTo(404);

            // One sentence, two ids. The ONLY thing that may differ between the two answers
            // is the id the caller itself sent — nothing about where the comment really
            // lives, nothing about whether it exists at all. A caller that learned the
            // difference could walk ids and map discussions it is not allowed to read.
            String oneSentence = "Comment \\d+ does not exist on work item \\d+";
            String foreignMessage = foreign.get("message").asText();
            String missingMessage = missing.get("message").asText();

            assertThat(foreignMessage)
                    .as("the foreign-comment answer, spelled out")
                    .isEqualTo("Comment " + commentOnB + " does not exist on work item " + itemA);
            assertThat(missingMessage)
                    .as("the no-such-comment answer, spelled out")
                    .isEqualTo("Comment 999999 does not exist on work item " + itemA);
            assertThat(foreignMessage).as("no extra information in either answer")
                    .matches(oneSentence);
            assertThat(missingMessage).as("the same sentence, id for id")
                    .matches(oneSentence);
        }

        @Test
        @DisplayName("an item that does not exist is 404 whatever comment id is addressed")
        void unknownItemIs404() throws Exception {
            getCommentJson(999_999L, 1L);
            assertThat(lastStatus).isEqualTo(404);
        }
    }

    // ── Access: measured against the list, not restated ───────────────────────

    @Nested
    @DisplayName("access is the comment list's access")
    class Ownership {

        @Test
        @DisplayName("a project the caller does not see answers identically on both reads")
        void invisibleProjectAnswersExactlyLikeTheList() throws Exception {
            // Foreign PRIVATE project: the list answers 404 (existence not revealed).
            authenticate(STRANGER, strangerActorId);
            Long privateItem = createItem("W248 private discussion", privateProjectId);
            Long privateComment = postComment(privateItem, "note", "for the owner's eyes only", null);

            authenticate(OWNER, ownerActorId);
            listJson(privateItem);
            int privateListStatus = lastListStatus;
            getCommentJson(privateItem, privateComment);
            int privateSingleStatus = lastStatus;

            assertThat(privateListStatus).as("measured, not assumed: the list's answer").isEqualTo(404);
            assertThat(privateSingleStatus).as("the single read must be neither looser nor stricter")
                    .isEqualTo(privateListStatus);

            // Foreign PUBLIC project the caller has no role in: the list answers 403.
            authenticate(STRANGER, strangerActorId);
            Long publicItem = createItem("W248 public but not yours", strangerPublicProjectId);
            Long publicComment = postComment(publicItem, "note", "not your project", null);

            authenticate(OWNER, ownerActorId);
            listJson(publicItem);
            int publicListStatus = lastListStatus;
            getCommentJson(publicItem, publicComment);
            int publicSingleStatus = lastStatus;

            assertThat(publicListStatus)
                    .as("measured: the list's answer on a foreign public item")
                    .isEqualTo(403);
            assertThat(publicSingleStatus).isEqualTo(publicListStatus);
        }

        @Test
        @DisplayName("a role in that project opens both reads — membership, not ownership")
        void projectMemberReadsForeignPublicComment() throws Exception {
            authenticate(STRANGER, strangerActorId);
            Long publicItem = createItem("W248 public, member reads", strangerPublicProjectId);
            Long publicComment = postComment(publicItem, "note", "visible to members", null);

            addProjectActor(strangerPublicProjectId, ownerActorId, ProjectActor.ROLE_WORKER);
            authenticate(OWNER, ownerActorId);

            JsonNode dto = getCommentJson(publicItem, publicComment);
            assertThat(lastStatus).isEqualTo(200);
            assertThat(dto.get("body").asText()).isEqualTo("visible to members");
            assertThat(listJson(publicItem).get("totalElements").asInt()).isEqualTo(1);
            assertThat(lastListStatus).isEqualTo(200);
        }

        @Test
        @DisplayName("an ADMIN user reads a foreign private comment, as on the list")
        void adminReadsForeignPrivateComment() throws Exception {
            authenticate(STRANGER, strangerActorId);
            Long privateItem = createItem("W248 private discussion", privateProjectId);
            Long privateComment = postComment(privateItem, "note", "private note", null);

            // WIKI4AI-141: the ADMIN-role visibility branch is a human-session path.
            authenticateSession(ADMIN);
            JsonNode dto = getCommentJson(privateItem, privateComment);
            assertThat(lastStatus).isEqualTo(200);
            assertThat(dto.get("body").asText()).isEqualTo("private note");
        }
    }
}
