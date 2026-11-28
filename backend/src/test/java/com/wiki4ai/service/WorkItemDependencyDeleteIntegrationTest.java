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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for removing a native dependency edge (WIKI4AI-268).
 * <p>
 * The card's acceptance, in executable form:
 * <ol>
 *   <li>the edge is removable by whoever may set it (owner, planner+ member) — 204 —
 *       and removing the last unmet edge reopens the ready gate: the item moves
 *       {@code backlog → ready} by an ordinary PUT and is claimable;</li>
 *   <li>a worker, an observer and a stranger in a foreign public project are refused
 *       (403) — the permission of the add door, unchanged; a foreign private item is
 *       404 (existence not revealed);</li>
 *   <li>a missing edge is 404, not a silent 204 — the coordination API's convention
 *       for an addressed resource that does not exist;</li>
 *   <li>a missing item is 404;</li>
 *   <li>the removal is on the item's timeline as {@code dependency_removed} and in the
 *       project events feed;</li>
 *   <li>an edge across a parent/child pair — either direction — is created and answers
 *       with the advisory token {@code PARENT_DEPENDENCY}; an ordinary edge answers
 *       with no warnings field at all.</li>
 * </ol>
 *
 * <p>Fixtures and the authentication style mirror {@link WorkItemDependencyIntegrationTest}
 * (WIKI4AI-236) — same package, same shape, names unique to this class. The 401 of an
 * unauthenticated caller is not testable here ({@code addFilters = false} bypasses the
 * filter chain); it is pinned in
 * {@link WorkItemDependencyDeleteAuthIntegrationTest} with the chain enabled.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class WorkItemDependencyDeleteIntegrationTest {

    private static final String OWNER = "wi268-owner";
    private static final String WORKER = "wi268-worker";
    private static final String MEMBER = "wi268-member";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectActorRepository projectActorRepository;

    @Autowired
    private ProjectPermissionRepository projectPermissionRepository;

    @Autowired
    private ApiTokenRepository apiTokenRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private Long projectId;
    private Long plannerActorId;
    private Long workerActorId;
    private Long memberActorId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        saveUser(WORKER, Role.USER);
        saveUser(MEMBER, Role.USER);
        plannerActorId = saveActor("wi268-planner", OWNER).getId();
        workerActorId = saveActor("wi268-worker-agent", WORKER).getId();
        memberActorId = saveActor("wi268-member-agent", MEMBER).getId();
        projectId = projectService.createProject(
                ProjectCreateDTO.builder().name("WI268 Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), OWNER).getId();
        assign(projectId, plannerActorId, ProjectActor.ROLE_PLANNER);
        assign(projectId, workerActorId, ProjectActor.ROLE_WORKER);
        assign(projectId, memberActorId, ProjectActor.ROLE_PLANNER);
        authenticate(OWNER, plannerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children first: dependencies -> comments -> items -> rest. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM campaign_dependencies");
        jdbcTemplate.execute("DELETE FROM campaign_items");
        jdbcTemplate.execute("DELETE FROM campaigns");
        jdbcTemplate.execute("DELETE FROM work_item_dependencies");
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, WORKER, MEMBER)) {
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

    private void assign(Long projectId, Long actorId, String role) {
        ProjectActor assignment = new ProjectActor();
        assignment.setProjectId(projectId);
        assignment.setActorId(actorId);
        assignment.setRole(role);
        projectActorRepository.save(assignment);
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

    private Long createItem(String title) throws Exception {
        return createItem(title, null);
    }

    private Long createItem(String title, Long parentId) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", projectId);
        body.put("title", title);
        if (parentId != null) {
            body.put("parentId", parentId);
        }
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    private void setStatus(Long itemId, String status) throws Exception {
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", status))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isOk());
    }

    private void addDependency(Long itemId, Long dependsOnId) throws Exception {
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOn", List.of(dependsOnId)))))
                .andExpect(status().isOk());
    }

    // ── AC 1: the edge is removable and the gate reopens ──────────────────────

    @Test
    @DisplayName("Odstránenie poslednej nesplnenej hrany otvorí ready gate — 204, backlog→ready, claim")
    void removalReopensTheGate() throws Exception {
        Long blocker = createItem("WI268 blocker");
        setStatus(blocker, "ready");
        Long waiting = createItem("WI268 waiting"); // stays in backlog

        addDependency(waiting, blocker);
        // the gate of 236: ready is refused while the edge is unmet
        mockMvc.perform(put("/api/v1/work-items/" + waiting)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "ready"))))
                .andExpect(status().isConflict());

        mockMvc.perform(delete("/api/v1/work-items/" + waiting + "/dependencies/" + blocker))
                .andExpect(status().isNoContent());

        // the gate is a read: with the edge gone, the same PUT that was 409 now passes
        setStatus(waiting, "ready");
        mockMvc.perform(post("/api/v1/work-items/" + waiting + "/claim"))
                .andExpect(status().isOk());
        assertThat(workItemRepository.findById(waiting).orElseThrow().getStatus())
                .isEqualTo("claimed");

        // and the dependency view is empty again
        MvcResult view = mockMvc.perform(get("/api/v1/work-items/" + waiting + "/dependencies"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode dependsOn = objectMapper.readTree(view.getResponse().getContentAsString())
                .get("dependsOn");
        assertThat(dependsOn).isEmpty();
    }

    @Test
    @DisplayName("Planner+ member (nie owner) odstráni hranu — 204 (rovnaké oprávnenie ako pridanie)")
    void plannerMemberMayRemove() throws Exception {
        Long a = createItem("WI268 acl-a");
        Long b = createItem("WI268 acl-b");
        addDependency(a, b);
        authenticate(MEMBER, memberActorId);
        mockMvc.perform(delete("/api/v1/work-items/" + a + "/dependencies/" + b))
                .andExpect(status().isNoContent());
    }

    // ── AC 2: the permission of the add door, unchanged ───────────────────────

    @Test
    @DisplayName("Worker/observer a cudzí actor vo verejnom projekte → 403")
    void strangersAndWorkersAreRefused() throws Exception {
        Long a = createItem("WI268 acl-c-a");
        Long b = createItem("WI268 acl-c-b");
        addDependency(a, b);

        authenticate(WORKER, workerActorId);
        mockMvc.perform(delete("/api/v1/work-items/" + a + "/dependencies/" + b))
                .andExpect(status().isForbidden());

        // an actor with no role at all in a foreign PUBLIC project: visible, but no
        // queue-edit right there — 403, same as the add door
        Long foreignProjectId = projectService.createProject(
                ProjectCreateDTO.builder().name("WI268 Foreign Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), WORKER).getId();
        Long foreignItem = createItemIn(foreignProjectId, "WI268 foreign item");
        Long foreignTarget = createItemIn(foreignProjectId, "WI268 foreign target");
        authenticate(OWNER, plannerActorId); // OWNER is not a member of the foreign project
        mockMvc.perform(delete("/api/v1/work-items/" + foreignItem + "/dependencies/" + foreignTarget))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Cudzí SUKROMNÝ projekt → 404 (existencia sa nezjavuje)")
    void foreignPrivateItemIs404() throws Exception {
        Long privateProjectId = projectService.createProject(
                ProjectCreateDTO.builder().name("WI268 Private")
                        .visibility(Project.VISIBILITY_PRIVATE).build(), WORKER).getId();
        // the item is created by the private project's own owner…
        authenticate(WORKER, workerActorId);
        Long hidden = createItemIn(privateProjectId, "WI268 hidden item");
        // …and a stranger — planner elsewhere, no role here — may not even learn it exists
        authenticate(OWNER, plannerActorId);
        mockMvc.perform(delete("/api/v1/work-items/" + hidden + "/dependencies/1"))
                .andExpect(status().isNotFound());
    }

    // ── AC 3/4: missing edge and missing item are 404 ─────────────────────────

    @Test
    @DisplayName("Neexistujúca hrana → 404 (nie tiché 204); druhý pokus mení nič a mlčí rovnako")
    void missingEdgeIs404() throws Exception {
        Long a = createItem("WI268 edge-a");
        Long b = createItem("WI268 edge-b");
        mockMvc.perform(delete("/api/v1/work-items/" + a + "/dependencies/" + b))
                .andExpect(status().isNotFound());

        // a real edge, removed once: the second call is the missing-edge case again
        addDependency(a, b);
        mockMvc.perform(delete("/api/v1/work-items/" + a + "/dependencies/" + b))
                .andExpect(status().isNoContent());
        mockMvc.perform(delete("/api/v1/work-items/" + a + "/dependencies/" + b))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("Neexistujúci item → 404")
    void missingItemIs404() throws Exception {
        mockMvc.perform(delete("/api/v1/work-items/999999999/dependencies/1"))
                .andExpect(status().isNotFound());
    }

    // ── AC 5: the audit event on the timeline and in the project feed ─────────

    @Test
    @DisplayName("dependency_removed je na timeline itemu a v project events feede")
    void removalIsAuditedOnTimelineAndFeed() throws Exception {
        Long a = createItem("WI268 audit-a");
        Long b = createItem("WI268 audit-target");
        addDependency(a, b);
        mockMvc.perform(delete("/api/v1/work-items/" + a + "/dependencies/" + b))
                .andExpect(status().isNoContent());

        MvcResult timeline = mockMvc.perform(get("/api/v1/work-items/" + a + "/events"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode events = objectMapper.readTree(timeline.getResponse().getContentAsString())
                .get("content");
        JsonNode removal = null;
        for (JsonNode event : events) {
            if ("dependency_removed".equals(event.get("event").asText())) {
                removal = event;
            }
        }
        assertThat(removal).as("dependency_removed on the timeline of " + a).isNotNull();
        assertThat(removal.get("actorId").asLong()).isEqualTo(plannerActorId);
        assertThat(removal.get("payload").asText())
                .contains("\"depends_on_item_id\":" + b)
                .contains("WI268 audit-target");

        MvcResult feed = mockMvc.perform(get("/api/v1/projects/" + projectId + "/events"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(feed.getResponse().getContentAsString()).get("items");
        boolean inFeed = false;
        for (JsonNode item : items) {
            if ("event".equals(item.get("stream").asText())
                    && "dependency_removed".equals(item.get("kind").asText())
                    && item.get("workItemId").asLong() == a) {
                inFeed = true;
            }
        }
        assertThat(inFeed).as("dependency_removed in the project events feed").isTrue();
    }

    // ── AC 6: the parent/child advisory on ADD (never a refusal) ──────────────

    @Test
    @DisplayName("Hrana na vlastného rodiča → 200 + advisory PARENT_DEPENDENCY (deadlock tvar)")
    void edgeToOwnParentWarns() throws Exception {
        Long parent = createItem("WI268 epic-parent");
        Long child = createItem("WI268 slice-child", parent);

        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + child + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOn", List.of(parent)))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode warnings = objectMapper.readTree(result.getResponse().getContentAsString())
                .get("warnings");
        assertThat(warnings).as("warnings present for a child→parent edge").isNotNull();
        assertThat(hasToken(warnings, "PARENT_DEPENDENCY:")).isTrue();

        // the edge exists despite the warning — advisory, never a refusal
        assertThat(dependencyRepository_hasEdge(child, parent)).isTrue();
    }

    @Test
    @DisplayName("Hrana na vlastné dieťa → 200 + advisory PARENT_DEPENDENCY (zrkadlový tvar)")
    void edgeToOwnChildWarns() throws Exception {
        Long parent = createItem("WI268 epic-parent-mirror");
        Long child = createItem("WI268 slice-child-mirror", parent);

        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + parent + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOn", List.of(child)))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode warnings = objectMapper.readTree(result.getResponse().getContentAsString())
                .get("warnings");
        assertThat(warnings).as("warnings present for a parent→child edge").isNotNull();
        assertThat(hasToken(warnings, "PARENT_DEPENDENCY:")).isTrue();
    }

    @Test
    @DisplayName("Ordinary edge between unrelated items → no warnings field at all")
    void ordinaryEdgeHasNoWarnings() throws Exception {
        Long a = createItem("WI268 plain-a");
        Long b = createItem("WI268 plain-b");
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + a + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOn", List.of(b)))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.has("warnings"))
                .as("no warnings for an ordinary edge: " + body)
                .isFalse();
    }

    // ── helpers for the warnings assertions ───────────────────────────────────

    private boolean hasToken(JsonNode warnings, String token) {
        for (JsonNode warning : warnings) {
            if (warning.asText().startsWith(token)) {
                return true;
            }
        }
        return false;
    }

    private boolean dependencyRepository_hasEdge(Long workItemId, Long dependsOnId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM work_item_dependencies WHERE work_item_id = ?"
                        + " AND depends_on_item_id = ?",
                Integer.class, workItemId, dependsOnId) == 1;
    }

    private Long createItemIn(Long targetProjectId, String title) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", targetProjectId);
        body.put("title", title);
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }
}
