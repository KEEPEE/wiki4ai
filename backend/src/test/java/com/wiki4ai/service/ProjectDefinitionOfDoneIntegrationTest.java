package com.wiki4ai.service;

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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for the per-project definition of done (WIKI4AI-236 vrstva 2).
 * <p>
 * The regression clause is the first-class citizen here: a project WITHOUT a
 * definition must reach {@code done} exactly as before — the WIKI4AI-150 result
 * comment, the 409 when it is missing, nothing else. Only a project that carries
 * a definition sees the new rule, and its refusal is the card's 422 with the
 * token {@code DEFINITION_OF_DONE_UNMET}.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class ProjectDefinitionOfDoneIntegrationTest {

    private static final String OWNER = "dod-owner";
    private static final String WORKER = "dod-worker";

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
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private Long projectId;
    private Long ownerActorId;
    private Long workerActorId;

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        saveUser(WORKER, Role.USER);
        ownerActorId = saveActor("dod-owner-agent", OWNER).getId();
        workerActorId = saveActor("dod-worker-agent", WORKER).getId();
        projectId = projectServiceCreate();
        assign(projectId, ownerActorId, ProjectActor.ROLE_ADMIN);
        assign(projectId, workerActorId, ProjectActor.ROLE_WORKER);
        authenticate(OWNER, ownerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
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

    private Long projectServiceCreate() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                ProjectCreateDTO.builder().name("DOD Project")
                                        .visibility(Project.VISIBILITY_PUBLIC).build())))
                .andExpect(status().isCreated())
                .andReturn();
        // createProject answers through the slug-based surface; the id is on the body.
        return objectMapper.readTree(r.getResponse().getContentAsString()).get("id").asLong();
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

    /** Create an item and drive it to 'review' over the real endpoints. */
    private Long itemToReview(String title) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", projectId);
        body.put("title", title);
        MvcResult r = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        Long id = objectMapper.readTree(r.getResponse().getContentAsString()).get("id").asLong();
        authenticate(WORKER, workerActorId);
        mockMvc.perform(put("/api/v1/work-items/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ready\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/work-items/" + id + "/claim"))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/v1/work-items/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"running\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(put("/api/v1/work-items/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"review\"}"))
                .andExpect(status().isOk());
        return id;
    }

    private void addResultComment(Long itemId, Map<String, Object> payload) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", "result");
        body.put("body", "what was produced");
        body.put("payload", payload);
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated());
    }

    private Map<String, Object> plainResultPayload() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("where", "main");
        payload.put("next", "none");
        payload.put("artifacts", List.of("commit abc123"));
        return payload;
    }

    private void setDefinition(String definition) throws Exception {
        mockMvc.perform(post("/api/v1/projects/" + projectId + "/definition-of-done")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("definitionOfDone", definition))))
                .andExpect(status().isOk());
    }

    private void toDone(Long itemId, int expected) throws Exception {
        mockMvc.perform(put("/api/v1/work-items/" + itemId).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"done\"}"))
                .andExpect(status().is(expected));
    }

    // ── The regression clause (D-85) ──────────────────────────────────────────

    @Nested
    class WithoutDefinition {

        @Test
        @DisplayName("a project without a definition reaches done exactly as before")
        void doneUnchangedWithoutDefinition() throws Exception {
            Long id = itemToReview("No definition here");
            addResultComment(id, plainResultPayload());
            toDone(id, 200);
            assertThat(workItemRepository.findById(id).orElseThrow().getStatus())
                    .isEqualTo("done");
        }

        @Test
        @DisplayName("without a definition, the 150 invariant still answers 409, not 422")
        void missingResultStillFortyNine() throws Exception {
            Long id = itemToReview("No result comment");
            mockMvc.perform(put("/api/v1/work-items/" + id).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"done\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString(
                                    WorkItemService.RESULT_COMMENT_REQUIRED)));
        }
    }

    // ── The new rule ──────────────────────────────────────────────────────────

    @Nested
    class WithDefinition {

        @Test
        @DisplayName("definition result:tested without a tested result → 422 DEFINITION_OF_DONE_UNMET")
        void unmetDefinitionIs422() throws Exception {
            setDefinition("result:tested");
            Long id = itemToReview("Untested work");
            addResultComment(id, plainResultPayload());
            mockMvc.perform(put("/api/v1/work-items/" + id).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"done\"}"))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("DEFINITION_OF_DONE_UNMET")));
            assertThat(workItemRepository.findById(id).orElseThrow().getStatus())
                    .isEqualTo("review");
        }

        @Test
        @DisplayName("definition met (result payload carries tested) → done passes")
        void metDefinitionPasses() throws Exception {
            setDefinition("result:tested");
            Long id = itemToReview("Tested work");
            Map<String, Object> payload = plainResultPayload();
            payload.put("tested", "https://dev.example/tests/login#42");
            addResultComment(id, payload);
            toDone(id, 200);
        }

        @Test
        @DisplayName("a blank tested value does not satisfy the definition")
        void blankTestedIs422() throws Exception {
            setDefinition("result:tested");
            Long id = itemToReview("Blank tested");
            Map<String, Object> payload = plainResultPayload();
            payload.put("tested", "   ");
            addResultComment(id, payload);
            toDone(id, 422);
        }

        @Test
        @DisplayName("no result comment at all in a defined project: 150's 409 answers first")
        void noResultAtAllStays409() throws Exception {
            setDefinition("result:tested");
            Long id = itemToReview("Nothing written");
            mockMvc.perform(put("/api/v1/work-items/" + id).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"done\"}"))
                    .andExpect(status().isConflict());
        }
    }

    // ── The definition surface ────────────────────────────────────────────────

    @Nested
    class DefinitionSurface {

        @Test
        @DisplayName("GET reads null for an undefined project and the parsed parts after a set")
        void getRoundTrip() throws Exception {
            mockMvc.perform(get("/api/v1/projects/" + projectId + "/definition-of-done"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.definitionOfDone").doesNotExist())
                    .andExpect(jsonPath("$.requirements").isArray());
            setDefinition("result:tested");
            mockMvc.perform(get("/api/v1/projects/" + projectId + "/definition-of-done"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.definitionOfDone").value("result:tested"))
                    .andExpect(jsonPath("$.requirements[0]").value("result:tested"));
        }

        @Test
        @DisplayName("a worker cannot set the definition — it is governance (403)")
        void workerCannotSet() throws Exception {
            authenticate(WORKER, workerActorId);
            mockMvc.perform(post("/api/v1/projects/" + projectId + "/definition-of-done")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"definitionOfDone\":\"result:tested\"}"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("an unparsable requirement is a 400 at the write door")
        void badGrammarIs400() throws Exception {
            mockMvc.perform(post("/api/v1/projects/" + projectId + "/definition-of-done")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"definitionOfDone\":\"banana\"}"))
                    .andExpect(status().isBadRequest());
        }

        @Test
        @DisplayName("clearing the definition returns the project to the pre-236 behaviour")
        void clearRestoresOldBehaviour() throws Exception {
            setDefinition("result:tested");
            Long id = itemToReview("Cleared path");
            addResultComment(id, plainResultPayload());
            toDone(id, 422);
            authenticate(OWNER, ownerActorId);
            mockMvc.perform(post("/api/v1/projects/" + projectId + "/definition-of-done")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"definitionOfDone\":\"\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.definitionOfDone").doesNotExist());
            Long second = itemToReview("After clearing");
            addResultComment(second, plainResultPayload());
            toDone(second, 200);
        }
    }
}
