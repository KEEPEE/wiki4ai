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
import com.wiki4ai.repository.WorkItemEventRepository;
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

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-222: the project event feed — its cursor, its access rule, and the
 * reaper named as the actor of a reaped lease.
 *
 * <h2>The two acceptance criteria of the card</h2>
 * {@link #twoCallsWithAnUnchangedCursorReturnNothing()} and
 * {@link #reapedLeaseAppearsWithSystemReaperAsActor()} are the card's ACs, named
 * as the claims they prove.
 *
 * <h2>Fixtures</h2>
 * Same shape as {@code ActorInboxIntegrationTest}: a public project owned by
 * OWNER with a WORKER actor doing the work and a VIEWER actor (the card's
 * watchdog, owned by a separate user so the viewer path is really exercised)
 * reading the feed; a private project owned by STRANGER for the 404. State is
 * cleaned before and after each test; comments and events go by native DELETE
 * because their repositories refuse {@code deleteAll()}.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-222: project event feed — cursor, access, reaper actor")
class ProjectEventFeedIntegrationTest {

    private static final String OWNER = "wi222_owner";
    private static final String WATCH = "wi222_watch";
    private static final String STRANGER = "wi222_stranger";
    private static final String ADMIN = "wi222_admin";

    private static final String WORKER_HANDLE = "wi222-worker";
    private static final String WATCH_HANDLE = "wi222-watch";
    private static final String STRANGER_HANDLE = "wi222-stranger-agent";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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

    private Long workerActorId;
    private Long watchActorId;
    private Long strangerActorId;
    private Long publicProjectId;
    private Long strangerProjectId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(WATCH, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveUser(ADMIN, Role.ADMIN);

        workerActorId = saveActor(WORKER_HANDLE, OWNER).getId();
        watchActorId = saveActor(WATCH_HANDLE, WATCH).getId();
        strangerActorId = saveActor(STRANGER_HANDLE, STRANGER).getId();

        publicProjectId = createProject("WI222 Public", Project.VISIBILITY_PUBLIC, OWNER);
        strangerProjectId = createProject("WI222 Stranger", Project.VISIBILITY_PRIVATE, STRANGER);

        // The worker does the work; the watchdog holds only 'viewer' — the role the
        // card names for its consumer, so the viewer path is the one under test.
        addProjectActor(publicProjectId, workerActorId, ProjectActor.ROLE_WORKER);
        addProjectActor(publicProjectId, watchActorId, ProjectActor.ROLE_VIEWER);
    }

    // ── The card's acceptance criteria ────────────────────────────────────────

    @Test
    @DisplayName("AC: two calls with an unchanged cursor return nothing new")
    void twoCallsWithAnUnchangedCursorReturnNothing() throws Exception {
        authenticate(OWNER, workerActorId);
        Long itemId = createItem("WI222 cursor item", publicProjectId);
        postComment(itemId, "note", "a note for the feed", null);

        authenticate(WATCH, watchActorId);
        JsonNode first = readFeed(publicProjectId, null, null);
        assertThat(first.get("items")).hasSize(2); // created + note
        String cursor = first.get("nextCursor").asText();

        JsonNode second = readFeed(publicProjectId, cursor, null);
        assertThat(second.get("items")).isEmpty();
        // The cursor is still handed back: the caller keeps polling with it.
        assertThat(second.get("nextCursor").asText()).isNotBlank();

        JsonNode third = readFeed(publicProjectId, second.get("nextCursor").asText(), null);
        assertThat(third.get("items")).isEmpty();
    }

    @Test
    @DisplayName("AC: a reaped lease appears as an event with actor 'system/reaper'")
    void reapedLeaseAppearsWithSystemReaperAsActor() throws Exception {
        authenticate(OWNER, workerActorId);
        Long itemId = createClaimedItem("WI222 slipping away", publicProjectId);

        // The lease moves into the past so the reaper's own sweep produces the event,
        // exactly as in the inbox test — no hand-written event row.
        jdbcTemplate.update("UPDATE work_items SET lease_expires_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(5)), itemId);
        assertThat(workItemLeaseReaper.releaseExpired()).isGreaterThanOrEqualTo(1);

        authenticate(WATCH, watchActorId);
        JsonNode feed = readFeed(publicProjectId, null, null);
        JsonNode reaped = firstOfKind(feed.get("items"), "lease_expired");

        assertThat(reaped).isNotNull();
        assertThat(reaped.get("stream").asText()).isEqualTo("event");
        assertThat(reaped.get("workItemId").asLong()).isEqualTo(itemId);
        assertThat(reaped.get("actorHandle").asText()).isEqualTo("system/reaper");
        // The actor the stored row attributes is not erased — it becomes the subject.
        assertThat(reaped.get("subjectActorId").asLong()).isEqualTo(workerActorId);
        assertThat(reaped.get("subjectActorHandle").asText()).isEqualTo(WORKER_HANDLE);
        assertThat(reaped.get("fromStatus").asText()).isEqualTo("claimed");
        assertThat(reaped.get("toStatus").asText()).isEqualTo("ready");
    }

    // ── Pagination and ordering ───────────────────────────────────────────────

    @Test
    @DisplayName("a limit=1 walk returns every row of both streams exactly once")
    void paginationWalksEveryRowExactlyOnce() throws Exception {
        authenticate(OWNER, workerActorId);
        Long first = createItem("WI222 page one", publicProjectId);
        Long second = createItem("WI222 page two", publicProjectId);
        postComment(first, "note", "note one", null);
        postComment(second, "note", "note two", null);

        authenticate(WATCH, watchActorId);
        List<String> seen = new ArrayList<>();
        String cursor = null;
        for (int guard = 0; guard < 20; guard++) {
            JsonNode page = readFeed(publicProjectId, cursor, 1);
            JsonNode items = page.get("items");
            if (items.isEmpty()) {
                break;
            }
            // limit is PER STREAM (the inbox convention), so one page carries at most
            // one row of each stream — never more than two.
            assertThat(items.size()).isBetween(1, 2);
            for (JsonNode item : items) {
                seen.add(item.get("stream").asText() + ":" + item.get("id").asLong());
            }
            cursor = page.get("nextCursor").asText();
        }
        // 2 created events + 2 note comments; nothing duplicated, nothing skipped.
        assertThat(seen).hasSize(4).doesNotHaveDuplicates();
        assertThat(seen.stream().filter(s -> s.startsWith("event:")).count()).isEqualTo(2);
        assertThat(seen.stream().filter(s -> s.startsWith("comment:")).count()).isEqualTo(2);
    }

    @Test
    @DisplayName("a handoff comment surfaces with its decoded to_handle")
    void handoffSurfacesWithToHandle() throws Exception {
        authenticate(OWNER, workerActorId);
        Long itemId = createItem("WI222 handoff item", publicProjectId);
        postComment(itemId, "handoff", "please take this one",
                Map.of("to_handle", WATCH_HANDLE, "context", "next step"));

        authenticate(WATCH, watchActorId);
        JsonNode feed = readFeed(publicProjectId, null, null);
        JsonNode handoff = firstOfKind(feed.get("items"), "handoff");
        assertThat(handoff).isNotNull();
        assertThat(handoff.get("stream").asText()).isEqualTo("comment");
        assertThat(handoff.get("toHandle").asText()).isEqualTo(WATCH_HANDLE);
        assertThat(handoff.get("actorHandle").asText()).isEqualTo(WORKER_HANDLE);
        assertThat(handoff.get("workItemTitle").asText()).isEqualTo("WI222 handoff item");
    }

    @Test
    @DisplayName("a retracted comment leaves the feed; its retraction stays")
    void retractedCommentLeavesTheFeed() throws Exception {
        authenticate(OWNER, workerActorId);
        Long itemId = createItem("WI222 retraction item", publicProjectId);
        long commentId = postComment(itemId, "note", "withdrawn statement", null);
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments/" + commentId + "/retract")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"wrong turn\"}"))
                .andExpect(status().isOk());

        authenticate(WATCH, watchActorId);
        JsonNode feed = readFeed(publicProjectId, null, null);
        List<Long> commentIds = new ArrayList<>();
        feed.get("items").forEach(item -> {
            if ("comment".equals(item.get("stream").asText())) {
                commentIds.add(item.get("id").asLong());
            }
        });
        assertThat(commentIds).doesNotContain(commentId);
        assertThat(commentIds).hasSize(1); // the retraction comment itself stays
    }

    // ── Access ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a viewer member reads the feed; a roleless stranger gets 403")
    void viewerReadsAndRolelessStrangerIsForbidden() throws Exception {
        authenticate(OWNER, workerActorId);
        createItem("WI222 access item", publicProjectId);

        authenticate(WATCH, watchActorId);
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/events"))
                .andExpect(status().isOk());

        authenticate(STRANGER, strangerActorId);
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/events"))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("a foreign private project is 404, not 403")
    void foreignPrivateProjectIsNotFound() throws Exception {
        authenticate(WATCH, watchActorId);
        mockMvc.perform(get("/api/v1/projects/" + strangerProjectId + "/events"))
                .andExpect(status().isNotFound());
    }

    // ── Request validation ────────────────────────────────────────────────────

    @Test
    @DisplayName("limit outside 1..50 and a malformed cursor are 400s naming the parameter")
    void limitAndCursorAreValidated() throws Exception {
        authenticate(WATCH, watchActorId);
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/events").param("limit", "0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("limit")));
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/events").param("limit", "51"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("limit")));
        mockMvc.perform(get("/api/v1/projects/" + publicProjectId + "/events")
                        .param("cursor", "bm90LWEtY3Vyc29y"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("cursor")));
    }

    // ── Fixtures and helpers ──────────────────────────────────────────────────

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, WATCH, STRANGER, ADMIN)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
    }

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

    private Long createClaimedItem(String title, Long projectId) throws Exception {
        Long id = createItem(title, projectId);
        Map<String, Object> ready = new HashMap<>();
        ready.put("status", "ready");
        mockMvc.perform(put("/api/v1/work-items/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(ready)))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/work-items/" + id + "/claim"))
                .andExpect(status().isOk());
        return id;
    }

    private long postComment(Long itemId, String kind, String text, Map<String, Object> payload)
            throws Exception {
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
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    private JsonNode readFeed(Long projectId, String cursor, Integer limit) throws Exception {
        var request = get("/api/v1/projects/" + projectId + "/events");
        if (cursor != null) {
            request.param("cursor", cursor);
        }
        if (limit != null) {
            request.param("limit", String.valueOf(limit));
        }
        MvcResult result = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode firstOfKind(JsonNode items, String kind) {
        for (JsonNode item : items) {
            if (kind.equals(item.get("kind").asText())) {
                return item;
            }
        }
        return null;
    }
}
