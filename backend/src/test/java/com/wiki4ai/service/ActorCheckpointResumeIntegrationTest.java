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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-226: the checkpoint as a first-class handoff object, end to end.
 *
 * <p>The AC of the card, each in one test: an incomplete checkpoint structure is a 422
 * naming the missing fields; a complete checkpoint saves and reads back through the
 * reads that already exist — {@code GET .../comments} and the inbox — with their shapes
 * unchanged; a handoff without the block behaves exactly as before (regression); the
 * round-trip never drops "čo zostáva" ({@code remaining}); and a checkpoint whose
 * {@code next} names another checkpoint that names it back does not hang any read.
 *
 * <p>Fixtures and cleanup follow {@code WorkItemCommentIntegrationTest}: shared cached
 * H2, cleaned before every test, children first; security installed in the exact shape
 * {@code JwtAuthenticationFilter} produces for a {@code w4a_} token, so attribution and
 * the actor rules travel from the credential.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("Checkpoint handoff a resume (WIKI4AI-226)")
class ActorCheckpointResumeIntegrationTest {

    private static final String OWNER = "ckpt_owner";
    private static final String STRANGER = "ckpt_stranger";
    private static final String ADMIN = "ckpt_admin";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private ApiTokenRepository apiTokenRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ProjectService projectService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private Long agentActorId;
    private Long otherActorId;
    private Long projectId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveUser(ADMIN, Role.ADMIN);

        agentActorId = saveActor("ckpt-agent", OWNER, Actor.STATUS_ACTIVE).getId();
        otherActorId = saveActor("ckpt-other-agent", STRANGER, Actor.STATUS_ACTIVE).getId();

        projectId = projectService.createProject(
                ProjectCreateDTO.builder().name("CKPT Project").visibility(Project.VISIBILITY_PUBLIC)
                        .build(), OWNER).getId();
        // The handoff target rule of WIKI4AI-174: to_handle must name an active actor who
        // is a member of the project — the checkpoint is addressed to ckpt-agent itself.
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId).actorId(agentActorId).role("worker").build());

        authenticate(OWNER, agentActorId);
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
        for (String username : List.of(OWNER, STRANGER, ADMIN)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
    }

    // ── fixtures ──────────────────────────────────────────────────────────────

    private User saveUser(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(role);
        return userRepository.save(user);
    }

    private Actor saveActor(String handle, String ownerUsername, String status) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setStatus(status);
        actor.setOwnerUserId(userIdOf(ownerUsername));
        return actorRepository.save(actor);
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

    private void authenticateLegacyJwt(String username) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }

    private Long createItem(String title) throws Exception {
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

    private MvcResult postComment(Long itemId, Map<String, Object> commentBody) throws Exception {
        return mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(commentBody)))
                .andReturn();
    }

    private Map<String, Object> handoff(Map<String, Object> checkpoint) {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", "handoff");
        body.put("body", "checkpoint handoff");
        Map<String, Object> payload = new HashMap<>();
        payload.put("to_handle", "ckpt-agent");
        payload.put("context", "continuity of the session");
        if (checkpoint != null) {
            payload.put("checkpoint", checkpoint);
        }
        body.put("payload", payload);
        return body;
    }

    private Map<String, Object> checkpoint(String goal, List<String> done, List<String> remaining,
                                           String next) {
        Map<String, Object> block = new HashMap<>();
        block.put("goal", goal);
        block.put("done", done);
        block.put("remaining", remaining);
        block.put("next", next);
        return block;
    }

    private JsonNode getJson(String url) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get(url))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static TreeSet<String> fieldNames(JsonNode node) {
        TreeSet<String> names = new TreeSet<>();
        Iterator<String> it = node.fieldNames();
        while (it.hasNext()) {
            names.add(it.next());
        }
        return names;
    }

    // ── the AC ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("checkpoint s neúplnou štruktúrou → 422 s menami chýbajúcich polí")
    void incompleteCheckpointIs422NamingMissingFields() throws Exception {
        Long item = createItem("CKPT item");
        MvcResult result = postComment(item, handoff(checkpoint("half a state",
                List.of("one thing"), null, null)));

        assertThat(result.getResponse().getStatus()).isEqualTo(422);
        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("checkpoint.remaining").contains("checkpoint.next");
    }

    @Test
    @DisplayName("úplný checkpoint sa uloží a je čitateľný comments GET bez zmeny jeho tvaru")
    void completeCheckpointReadsThroughCommentsUnchangedShape() throws Exception {
        Long item = createItem("CKPT item");

        MvcResult plain = postComment(item, handoff(null));
        assertThat(plain.getResponse().getStatus()).isEqualTo(201);
        MvcResult saved = postComment(item, handoff(checkpoint("ship 226",
                List.of("contract", "endpoint"), List.of("MCP tools", "snapshots"),
                "wire checkpoint_save")));
        assertThat(saved.getResponse().getStatus()).isEqualTo(201);

        JsonNode comments = getJson("/api/v1/work-items/" + item + "/comments").get("content");
        JsonNode plainComment = null;
        JsonNode checkpointComment = null;
        for (JsonNode comment : comments) {
            JsonNode payload = comment.get("payload");
            if (payload != null && payload.has("checkpoint")) {
                checkpointComment = comment;
            } else {
                plainComment = comment;
            }
        }
        assertThat(checkpointComment).isNotNull();
        // The shape of the read is untouched: the checkpoint comment carries exactly the
        // fields a plain handoff comment carries — the block lives inside payload, which
        // was always free-form (D-85).
        assertThat(fieldNames(checkpointComment)).isEqualTo(fieldNames(plainComment));
        // Round-trip: "čo zostáva" survives storage byte-for-byte.
        assertThat(checkpointComment.get("payload").get("checkpoint").get("remaining"))
                .containsExactly(objectMapper.getNodeFactory().textNode("MCP tools"),
                        objectMapper.getNodeFactory().textNode("snapshots"));
    }

    @Test
    @DisplayName("resume vráti najnovší checkpoint; verzie sú id komentárov")
    void resumeReturnsTheNewestCheckpointVersion() throws Exception {
        Long item = createItem("CKPT item");
        postComment(item, handoff(checkpoint("v1 goal", List.of("a"),
                List.of("b - v1 remaining"), "v1 next")));
        MvcResult second = postComment(item, handoff(checkpoint("v2 goal", List.of("a", "b"),
                List.of("c - v2 remaining"), "v2 next")));
        long secondId = objectMapper.readTree(second.getResponse().getContentAsString())
                .get("id").asLong();

        JsonNode resume = getJson("/api/v1/actors/" + agentActorId + "/checkpoint-resume");
        assertThat(resume.get("commentId").asLong()).isEqualTo(secondId);
        assertThat(resume.get("actorHandle").asText()).isEqualTo("ckpt-agent");
        assertThat(resume.get("workItemId").asLong()).isEqualTo(item);
        assertThat(resume.get("savedAtUtc").asText()).endsWith("Z");
        // The structured object comes back whole — the harness that parses JSON needs no
        // text parsing at all.
        assertThat(resume.get("checkpoint").get("remaining").get(0).asText())
                .isEqualTo("c - v2 remaining");
        // The prompt door: text ready to paste, rendered from the same block.
        String prompt = resume.get("resumeText").asText();
        assertThat(prompt).contains("ckpt-agent").contains("v2 goal")
                .contains("Čo zostáva").contains("c - v2 remaining").contains("v2 next");
    }

    @Test
    @DisplayName("staré handoffy bez bloku sa správajú identicky (regresia)")
    void plainHandoffsBehaveIdentically() throws Exception {
        Long item = createItem("CKPT item");
        MvcResult plain = postComment(item, handoff(null));
        assertThat(plain.getResponse().getStatus()).isEqualTo(201);

        // No checkpoint anywhere → the resume door says 404; the handoff itself is stored
        // and read exactly as it was before this story.
        mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/checkpoint-resume"))
                .andExpect(status().isNotFound());

        JsonNode comments = getJson("/api/v1/work-items/" + item + "/comments").get("content");
        assertThat(comments.get(0).get("kind").asText()).isEqualTo("handoff");
        assertThat(comments.get(0).get("payload").has("checkpoint")).isFalse();
    }

    @Test
    @DisplayName("checkpoint je čitateľný aj inboxom — bez zmeny tvaru položky")
    void checkpointIsReadableThroughTheInboxUnchangedShape() throws Exception {
        Long item = createItem("CKPT item");
        postComment(item, handoff(null));
        postComment(item, handoff(checkpoint("inbox visible", List.of("x"),
                List.of("y"), "z")));

        JsonNode inbox = getJson("/api/v1/actors/" + agentActorId + "/inbox");
        List<JsonNode> handoffItems = new ArrayList<>();
        for (JsonNode entry : inbox.get("items")) {
            if ("handoff".equals(entry.path("kind").asText(null))) {
                handoffItems.add(entry);
            }
        }
        assertThat(handoffItems).hasSize(2);
        // The checkpoint handoff enters the same streams with the same fields as a plain
        // one — the inbox did not learn anything new about comment shapes.
        assertThat(fieldNames(handoffItems.get(0))).isEqualTo(fieldNames(handoffItems.get(1)));
    }

    @Test
    @DisplayName("checkpoint s tokenom odmietne secret guard (234) — 422, hodnota sa nevráti")
    void checkpointCarryingASecretIsRefused() throws Exception {
        Long item = createItem("CKPT item");
        MvcResult result = postComment(item, handoff(checkpoint("leaky",
                List.of("w4a_abcdefghij1234567890"), List.of("nothing"), "nope")));

        assertThat(result.getResponse().getStatus()).isEqualTo(422);
        // The guard names the finding class, never the value (WIKI4AI-234).
        assertThat(result.getResponse().getContentAsString())
                .doesNotContain("w4a_abcdefghij1234567890");
    }

    @Test
    @DisplayName("cyklus checkpointov nezavesí čítanie")
    void checkpointCycleDoesNotHangReads() throws Exception {
        Long first = createItem("CKPT cycle A");
        Long second = createItem("CKPT cycle B");
        // A names B, B names A — a back-link loop through 'next'.
        postComment(first, handoff(checkpoint("cycle A", List.of("a"),
                List.of("see item " + second), "continue on item " + second)));
        postComment(second, handoff(checkpoint("cycle B", List.of("b"),
                List.of("see item " + first), "continue on item " + first)));

        // The real assertion is the timeout: a read that followed 'next' edges could loop.
        org.junit.jupiter.api.Assertions.assertTimeout(Duration.ofSeconds(10), () -> {
            JsonNode resume = getJson("/api/v1/actors/" + agentActorId + "/checkpoint-resume");
            // The newest one wins; the read never follows the 'next' edges.
            assertThat(resume.get("workItemId").asLong()).isEqualTo(second);
            getJson("/api/v1/work-items/" + first + "/comments");
            getJson("/api/v1/work-items/" + second + "/comments");
        });
    }

    @Test
    @DisplayName("resume patrí len vlastnému actorovi (alebo ADMIN); legacy JWT je 403")
    void resumeAccessIsTheInboxRule() throws Exception {
        Long item = createItem("CKPT item");
        postComment(item, handoff(checkpoint("mine", List.of("a"), List.of("b"), "c")));

        // Another actor's token reading this actor's checkpoint → 403.
        authenticate(STRANGER, otherActorId);
        mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/checkpoint-resume"))
                .andExpect(status().isForbidden());

        // A credential naming no actor → 403, same as the inbox.
        authenticateLegacyJwt(OWNER);
        mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/checkpoint-resume"))
                .andExpect(status().isForbidden());

        // ADMIN reads any, like everywhere else in this project. WIKI4AI-141: that
        // ADMIN branch is the human-session path; an ADMIN-owned read/write token
        // no longer inherits the account's role.
        authenticateLegacyJwt(ADMIN);
        mockMvc.perform(get("/api/v1/actors/" + agentActorId + "/checkpoint-resume"))
                .andExpect(status().isOk());
    }
}
