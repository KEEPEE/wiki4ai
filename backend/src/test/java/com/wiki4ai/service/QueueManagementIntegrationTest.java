package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.ProjectDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.CampaignItemRepository;
import com.wiki4ai.repository.CampaignRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemDependencyRepository;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-237: the human-facing stack management over REST.
 *
 * Covers the card's management trio — retirement ({@code POST /work-items/{id}
 * /cancel} with its three dependent choices and the mandatory reason), the
 * dependency-guarded reorder ({@code POST /queue/reorder} refusing a move that
 * buries a dependency with 409 DEPENDENCY_BLOCKED and the blockers listed), and
 * the overview read ({@code GET /queue} ordering by the queue_next rules).
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class QueueManagementIntegrationTest {

    private static final String OWNER = "wi237-owner";
    private static final String WORKER = "wi237-worker";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private WorkItemDependencyRepository dependencyRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private ApiTokenRepository apiTokenRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private CampaignRepository campaignRepository;
    @Autowired private CampaignItemRepository campaignItemRepository;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    @Autowired private ProjectService projectService;

    private Long projectId;
    private Long agentActorId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        saveUser(WORKER, Role.USER);
        agentActorId = saveActor("wi237-agent", OWNER).getId();
        Long workerActorId = saveActor("wi237-worker-agent", WORKER).getId();
        projectId = createProject("WI237 Public", Project.VISIBILITY_PUBLIC, OWNER).getId();
        assign(projectId, agentActorId, ProjectActor.ROLE_PLANNER);
        assign(projectId, workerActorId, ProjectActor.ROLE_WORKER);
        authenticate(OWNER, agentActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_comment_mentions");
        jdbcTemplate.execute("DELETE FROM work_item_dependencies");
        jdbcTemplate.execute("DELETE FROM campaign_items");
        campaignRepository.deleteAll();
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, WORKER)) {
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

    private ProjectDTO createProject(String name, String visibility, String username) {
        return projectService.createProject(
                ProjectCreateDTO.builder().name(name).visibility(visibility).build(), username);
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

    private Long createItem(String title, List<String> labels) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", projectId);
        body.put("title", title);
        if (labels != null) {
            body.put("labels", labels);
        }
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    private void addDependency(Long itemId, Long dependsOnId) throws Exception {
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dependsOn\": [" + dependsOnId + "]}"))
                .andExpect(status().isOk());
    }

    private void setStatus(Long itemId, String status) throws Exception {
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"" + status + "\"}"))
                .andExpect(status().isOk());
    }

    // ── Cancel ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("cancel requires a reason and lands in 'cancelled', never deleting")
    void cancel_requires_reason_and_keeps_history() throws Exception {
        Long id = createItem("to retire", null);

        mockMvc.perform(post("/api/v1/work-items/" + id + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/work-items/" + id + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"duplicated by 231\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.item.status").value("cancelled"));

        assertThat(workItemRepository.findById(id)).isPresent()
                .get().satisfies(item -> assertThat(item.getStatus()).isEqualTo("cancelled"));
    }

    @Test
    @DisplayName("a claimed item cannot be cancelled quietly — 409 CANCEL_REQUIRES_RELEASE")
    void cancel_refuses_held_item() throws Exception {
        Long id = createItem("in flight", null);
        setStatus(id, "ready");
        mockMvc.perform(post("/api/v1/work-items/" + id + "/claim"))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/work-items/" + id + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"stop\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("CANCEL_REQUIRES_RELEASE")));

        assertThat(workItemRepository.findById(id).orElseThrow().getStatus()).isEqualTo("claimed");
    }

    @Test
    @DisplayName("cancel dependents=keep drops the edges, cancel cascades, redirect re-points")
    void cancel_three_dependent_choices() throws Exception {
        Long base = createItem("base", null);

        // keep: dependent runs free.
        Long keeper = createItem("keeper", null);
        addDependency(keeper, base);
        mockMvc.perform(post("/api/v1/work-items/" + base + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"obsolete\", \"dependents\": \"keep\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.released[0].id").value(keeper));
        assertThat(dependencyRepository.findByWorkItemId(keeper)).isEmpty();

        // cancel: dependents retire with the same reason.
        Long base2 = createItem("base2", null);
        Long child = createItem("child", null);
        addDependency(child, base2);
        mockMvc.perform(post("/api/v1/work-items/" + base2 + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"scope cut\", \"dependents\": \"cancel\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelled[0].id").value(child));
        assertThat(workItemRepository.findById(child).orElseThrow().getStatus())
                .isEqualTo("cancelled");

        // redirect: the edge moves onto another item.
        Long base3 = createItem("base3", null);
        Long redirectable = createItem("redirectable", null);
        Long other = createItem("other", null);
        addDependency(redirectable, base3);
        mockMvc.perform(post("/api/v1/work-items/" + base3 + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"merged\", \"dependents\": \"redirect\","
                                + " \"redirectTo\": " + other + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.redirected[0].id").value(redirectable));
        assertThat(dependencyRepository.findByWorkItemId(redirectable))
                .extracting(dep -> dep.getDependsOnItemId()).containsExactly(other);
    }

    @Test
    @DisplayName("a worker role cannot retire items — §6: workers propose, not manage")
    void cancel_requires_stack_role() throws Exception {
        Long id = createItem("worker cannot retire", null);
        Long workerActorId = actorRepository.findByHandle("wi237-worker-agent")
                .orElseThrow().getId();
        authenticate(WORKER, workerActorId);

        mockMvc.perform(post("/api/v1/work-items/" + id + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\": \"nope\"}"))
                .andExpect(status().isForbidden());
    }

    // ── Reorder ───────────────────────────────────────────────────────────────

    @Test
    @DisplayName("reorder re-lays the 244 queue labels; a move that buries a dependency is 409")
    void reorder_writes_labels_and_guards_dependencies() throws Exception {
        Long a = createItem("A", null);
        Long b = createItem("B", null);
        Long c = createItem("C", null);
        // Put all three in the agent's queue in order a, b, c.
        mockMvc.perform(post("/api/v1/projects/" + projectId + "/actors/" + agentActorId + "/queue")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"itemIds\": [" + a + ", " + b + ", " + c + "]}"))
                .andExpect(status().isOk());

        // Free move: c above a — no dependency forbids it.
        mockMvc.perform(post("/api/v1/queue/reorder")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\": " + projectId + ", \"itemIds\": ["
                                + c + ", " + a + ", " + b + "]}"))
                .andExpect(status().isOk());
        JsonNode labels = objectMapper.readTree(objectMapper.writeValueAsString(
                workItemRepository.findById(c).orElseThrow().getLabels()));
        assertThat(labels.asText()).contains("queue:" + agentActorId + ":1");

        // Guarded move: c waits for a; putting c above a is refused with the blockers listed.
        addDependency(c, a);
        mockMvc.perform(post("/api/v1/queue/reorder")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\": " + projectId + ", \"itemIds\": ["
                                + c + ", " + a + ", " + b + "]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("DEPENDENCY_BLOCKED")))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("waits for item " + a)));

        // The legal order still passes.
        mockMvc.perform(post("/api/v1/queue/reorder")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\": " + projectId + ", \"itemIds\": ["
                                + a + ", " + c + ", " + b + "]}"))
                .andExpect(status().isOk());
    }

    // ── View ──────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("GET /queue orders by campaign bug, then priority, then queue position")
    void stack_view_matches_pickup_order() throws Exception {
        Long backlog = createItem("backlog item", null);
        Long urgent = createItem("urgent queued", List.of("queue:" + agentActorId + ":2"));
        Long high = createItem("high queued", List.of("queue:" + agentActorId + ":1"));
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .put("/api/v1/work-items/" + urgent)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"priority\": \"urgent\", \"status\": \"ready\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .put("/api/v1/work-items/" + high)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"priority\": \"high\", \"status\": \"ready\"}"))
                .andExpect(status().isOk());
        setStatus(backlog, "ready");

        MvcResult result = mockMvc.perform(get("/api/v1/queue"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(result.getResponse().getContentAsString())
                .get("items");
        List<Long> order = new java.util.ArrayList<>();
        items.forEach(node -> order.add(node.get("itemId").asLong()));
        // priority beats queue position: urgent (pos 2) before high (pos 1),
        // and both before an item that is in no queue at all.
        assertThat(order).containsExactly(urgent, high, backlog);

        // A kind:bug item of an active campaign outranks everything.
        Long bug = createItem("prod on fire", List.of("kind:bug"));
        setStatus(bug, "ready");
        var campaign = campaignRepository.save(com.wiki4ai.model.Campaign.builder()
                .name("wi237-campaign").build());
        campaignItemRepository.save(com.wiki4ai.model.CampaignItem.builder()
                .campaignId(campaign.getId()).workItemId(bug).build());

        MvcResult second = mockMvc.perform(get("/api/v1/queue?campaign=wi237-campaign"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode filtered = objectMapper.readTree(second.getResponse().getContentAsString())
                .get("items");
        assertThat(filtered).hasSize(1);
        assertThat(filtered.get(0).get("itemId").asLong()).isEqualTo(bug);
        assertThat(filtered.get(0).get("bug").asBoolean()).isTrue();
    }
}
