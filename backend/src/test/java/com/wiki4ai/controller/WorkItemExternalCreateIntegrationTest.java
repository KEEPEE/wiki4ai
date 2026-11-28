package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.ProjectDTO;
import com.wiki4ai.external.live.ExternalHttpTransport;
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
import com.wiki4ai.service.ProjectService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-237 gap A: {@code POST /api/v1/work-items/{id}/external/create} over
 * REST — the stack form's „vytvoriť Jira úlohu cez adaptér".
 *
 * <p>The seam that is faked is the HTTP transport of the 231 adapter, not the
 * adapter and not the registry: the real {@code ExternalAdapterRegistry} builds
 * the real {@code JiraIssueAdapter} from configuration, so the test proves the
 * whole wiki4ai side of the door — routing, the §6 role gate, the
 * already-bound refusal, and that the ref the tracker returned lands on the
 * item. No socket is opened; the tracker URL is a {@code .invalid} host.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "wiki4ai.external.jira.base-url=https://smoke.tracker.invalid",
        "wiki4ai.external.jira.token=smoke-jira-token-7731",
        "wiki4ai.external.jira.email=",
})
@DisplayName("WIKI4AI-237 A: create externej úlohy cez adaptér (REST, fake transport)")
class WorkItemExternalCreateIntegrationTest {

    private static final String OWNER = "wi237a-owner";
    private static final String WORKER = "wi237a-worker";
    private static final String OUTSIDER = "wi237a-outsider";
    private static final String CREATE_URL = "https://smoke.tracker.invalid/rest/api/3/issue";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private ApiTokenRepository apiTokenRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    @Autowired private ProjectService projectService;

    /** The 231 transport: the only thing between wiki4ai and a tracker. */
    @MockBean private ExternalHttpTransport transport;

    private Long projectId;
    private Long privateProjectId;
    private Long plannerActorId;
    private Long workerActorId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        saveUser(WORKER, Role.USER);
        saveUser(OUTSIDER, Role.USER);
        plannerActorId = saveActor("wi237a-planner", OWNER).getId();
        workerActorId = saveActor("wi237a-worker-agent", WORKER).getId();
        projectId = createProject("WI237A Public", Project.VISIBILITY_PUBLIC, OWNER).getId();
        privateProjectId = createProject("WI237A Private", Project.VISIBILITY_PRIVATE, OWNER).getId();
        assign(projectId, plannerActorId, ProjectActor.ROLE_PLANNER);
        assign(projectId, workerActorId, ProjectActor.ROLE_WORKER);
        authenticate(OWNER, plannerActorId);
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
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, WORKER, OUTSIDER)) {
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

    private Long createItem(Long inProjectId, String title, String body) throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("projectId", inProjectId);
        payload.put("title", title);
        payload.put("body", body);
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    // ── The door ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("200: adaptér vytvorí SMOKE-42 a ref sa viaže na item")
    void createdIssueIsBoundToTheItem() throws Exception {
        when(transport.post(eq(CREATE_URL), any(), anyString()))
                .thenReturn("{\"id\":\"10001\",\"key\":\"SMOKE-42\"}");
        Long itemId = createItem(projectId, "Retire the legacy queue", "body of the item");

        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/external/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"jira\",\"projectRef\":\"SMOKE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalRef").value("SMOKE-42"))
                .andExpect(jsonPath("$.source").value("jira"))
                .andExpect(jsonPath("$.item.externalRef").value("SMOKE-42"));

        assertThat(workItemRepository.findById(itemId).orElseThrow().getExternalRef())
                .isEqualTo("SMOKE-42");
        // The tracker got the item's own title, not something invented for it.
        verify(transport).post(eq(CREATE_URL), any(), contains("Retire the legacy queue"));
    }

    @Test
    @DisplayName("409 ALREADY_BOUND: v trackeri nič nevznikne")
    void alreadyBoundItemCreatesNothing() throws Exception {
        Long itemId = createItem(projectId, "Bound already", null);
        workItemRepository.findById(itemId).ifPresent(item -> {
            item.setExternalRef("SMOKE-1");
            workItemRepository.save(item);
        });

        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/external/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"jira\",\"projectRef\":\"SMOKE\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("ALREADY_BOUND")));

        verify(transport, never()).post(anyString(), any(), anyString());
        assertThat(workItemRepository.findById(itemId).orElseThrow().getExternalRef())
                .isEqualTo("SMOKE-1");
    }

    @Test
    @DisplayName("400: chýbajúci source a neznámy source sú dve rôzne vety")
    void sourceIsRequiredAndNamed() throws Exception {
        Long itemId = createItem(projectId, "No source", null);

        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/external/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectRef\":\"SMOKE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("source is required")));

        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/external/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"trello\",\"projectRef\":\"SMOKE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("trello")));
        verify(transport, never()).post(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("400: projectRef je povinný — wiki4AI nehádže, do ktorého projektu filing mieri")
    void projectRefIsRequired() throws Exception {
        Long itemId = createItem(projectId, "No project ref", null);
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/external/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"jira\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("projectRef is required")));
    }

    @Test
    @DisplayName("403: worker v projekte len navrhuje — filing úlohy nedokáže")
    void workerMayNotFileIssues() throws Exception {
        Long itemId = createItem(projectId, "Worker cannot file", null);
        authenticate(WORKER, workerActorId);

        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/external/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"jira\",\"projectRef\":\"SMOKE\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("planner")));
        verify(transport, never()).post(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("404: cudzí súkromný projekt — existencia sa nezjaví")
    void foreignPrivateProjectIsFourOhFour() throws Exception {
        Long itemId = createItem(privateProjectId, "Private item", null);
        authenticate(OUTSIDER, null);

        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/external/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"jira\",\"projectRef\":\"SMOKE\"}"))
                .andExpect(status().isNotFound());
        verify(transport, never()).post(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("503: tracker odmietne vytvorenie — wiki item zostáva neviazaný")
    void trackerRefusalLeavesTheItemUnbound() throws Exception {
        when(transport.post(eq(CREATE_URL), any(), anyString()))
                .thenThrow(new com.wiki4ai.exception.ExternalAdapterException(
                        "the tracker answered HTTP 400"));
        Long itemId = createItem(projectId, "Refused by the tracker", null);

        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/external/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"jira\",\"projectRef\":\"SMOKE\"}"))
                .andExpect(status().isServiceUnavailable());

        assertThat(workItemRepository.findById(itemId).orElseThrow().getExternalRef()).isNull();
    }

    @Test
    @DisplayName("409: ref už patrí inému itemu — správa pomenuje vytvorenú úlohu, čo ostala vo trackeri")
    void takenRefIsReportedWithTheCreatedIssue() throws Exception {
        Long first = createItem(projectId, "First item", null);
        Long second = createItem(projectId, "Second item", null);
        workItemRepository.findById(first).ifPresent(item -> {
            item.setExternalRef("SMOKE-42");
            workItemRepository.save(item);
        });
        when(transport.post(eq(CREATE_URL), any(), anyString()))
                .thenReturn("{\"id\":\"10002\",\"key\":\"SMOKE-42\"}");

        mockMvc.perform(post("/api/v1/work-items/" + second + "/external/create")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"source\":\"jira\",\"projectRef\":\"SMOKE\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("SMOKE-42 WAS created")));

        assertThat(workItemRepository.findById(second).orElseThrow().getExternalRef()).isNull();
    }
}
