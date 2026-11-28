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
import com.wiki4ai.repository.ProjectExternalStatusMappingRepository;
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
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-255, the opt-in half: {@code wiki4ai.external-ref.validation=reject}.
 *
 * <p>The same detection as the warn test, the other answer: a ref no adapter
 * grammar can speak is refused on the write path with a 400 naming
 * {@code UNMAPPABLE_REF} — the name 231 MR3 already uses for the drift row, so
 * the client that reads drift and the client that gets refused read the same
 * vocabulary. This mode is NOT the default: switching it on is the non-additive
 * step D-100 routes through a second manager, and until then prod keeps warn.
 *
 * <p>Everything that is not the grammar question is pinned unchanged here too:
 * blank is still the blank-specific 400, a valid ref still round-trips, and
 * {@code clearExternalRef=true} still releases — reject governs the grammar,
 * not the doors around it (D-85).
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "wiki4ai.external-ref.validation=reject",
        "wiki4ai.external.jira.base-url=https://smoke.tracker.invalid",
        "wiki4ai.external.jira.token=smoke-jira-token-7731",
        "wiki4ai.external.jira.email=",
})
@DisplayName("WIKI4AI-255 reject (opt-in): neplatný ref = 400 UNMAPPABLE_REF na write path")
class WorkItemExternalRefRejectModeIntegrationTest {

    private static final String OWNER = "wi255r-owner";
    private static final String BAD_REF = "smoke-not a valid ref";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private ProjectExternalStatusMappingRepository mappingRepository;
    @Autowired private ApiTokenRepository apiTokenRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ProjectService projectService;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @MockBean private ExternalHttpTransport transport;

    private Long projectId;
    private Long plannerActorId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        plannerActorId = saveActor("wi255r-planner", OWNER).getId();
        projectId = createProject("WI255R Public", Project.VISIBILITY_PUBLIC, OWNER).getId();
        assign(projectId, plannerActorId, ProjectActor.ROLE_PLANNER);
        authenticate(OWNER, plannerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    private void cleanState() {
        mappingRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_comment_mentions");
        jdbcTemplate.execute("DELETE FROM work_item_dependencies");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);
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

    private void assign(Long inProjectId, Long actorId, String role) {
        ProjectActor assignment = new ProjectActor();
        assignment.setProjectId(inProjectId);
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
        Map<String, Object> payload = new HashMap<>();
        payload.put("projectId", projectId);
        payload.put("title", title);
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    private String refOf(Long itemId) {
        return workItemRepository.findById(itemId).orElseThrow().getExternalRef();
    }

    // ── reject: the grammar answers on the write path ─────────────────────────

    @Test
    @DisplayName("AC2 PUT: neplatný ref → 400 s UNMAPPABLE_REF a stĺpec ostáva nedotknutý")
    void rejectModeRefusesAnUnmappableRefOnPut() throws Exception {
        Long itemId = createItem("Would have been loose");
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"SMOKE-8\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"" + BAD_REF + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("UNMAPPABLE_REF")))
                .andExpect(jsonPath("$.message", containsString(BAD_REF)));

        // The refused write wrote nothing: the previous binding survives untouched.
        assertThat(refOf(itemId)).isEqualTo("SMOKE-8");
    }

    @Test
    @DisplayName("AC2 POST: neplatný ref pri create → 400 s UNMAPPABLE_REF")
    void rejectModeRefusesAnUnmappableRefOnCreate() throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("projectId", projectId);
        payload.put("title", "Would have been born loose");
        payload.put("externalRef", BAD_REF);

        mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("UNMAPPABLE_REF")));
    }

    @Test
    @DisplayName("D-85: 129 znakov už dnes padá na DTO stkope 128 — táto cesta sa nedotkla")
    void overlongRefKeepsItsExistingFourHundred() throws Exception {
        Long itemId = createItem("Too long to speak");
        String overlong = "SMOKE-" + "A".repeat(123); // 129 chars, over MAX_EXTERNAL_REF_LENGTH
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"" + overlong + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("128")));
    }

    @Test
    @DisplayName("AC3 platný ref: create aj PUT prejdú bez zmeny — reject nemení platnú cestu")
    void validRefIsUntouched() throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("projectId", projectId);
        payload.put("title", "Properly bound from birth");
        payload.put("externalRef", "SMOKE-9");
        MvcResult created = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        Long itemId = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asLong();

        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"SMOKE-10\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalRef").value("SMOKE-10"));
        assertThat(refOf(itemId)).isEqualTo("SMOKE-10");
    }

    @Test
    @DisplayName("AC4 prázdny ref ostáva blank-špecifická 400; clearExternalRef stále maže")
    void blankAndClearKeepTheirDoors() throws Exception {
        Long itemId = createItem("Doors around the grammar");
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("blank")));

        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"SMOKE-11\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clearExternalRef\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalRef").value(nullValue()));
        assertThat(refOf(itemId)).isNull();

        mockMvc.perform(get("/api/v1/projects/" + projectId + "/external-drift?source=jira"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }
}
