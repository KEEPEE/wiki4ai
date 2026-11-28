package com.wiki4ai.service;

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

import java.lang.reflect.Method;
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
 * Integration tests for the actor work queue (WIKI4AI-244): the ordered queue a
 * director sets over {@code POST /projects/{id}/actors/{actorId}/queue}, the
 * one-call answer of {@code GET /projects/{id}/actors/me/next}, and the
 * queue-empty notification that lands in the director's inbox through the
 * existing handoff/mention mechanism.
 * <p>
 * The queue is stored as {@code queue:<actorId>:<position>} labels — these tests
 * are also the executable statement of that decision: after a queue edit the
 * positions are visible on the items' label lists, and after a clearing edit
 * every {@code queue:<actorId>:*} token is gone.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class WorkItemQueueIntegrationTest {

    private static final String OWNER = "wi244-owner";
    private static final String WORKER = "wi244-worker";
    private static final String STRANGER = "wi244-stranger";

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

    @Autowired
    private ProjectService projectService;

    private Long agentActorId;    // the agent whose queue this is (worker in the project)
    private Long directorActorId; // the actor notified when the queue runs dry (admin in the project)
    private Long workerActorId;   // a second worker, used for the 403 on queue edits
    private Long strangerActorId; // actor with no role in the project
    private Long projectId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(WORKER, Role.USER);
        saveUser(STRANGER, Role.USER);

        agentActorId = saveActor("wi244-agent", OWNER).getId();
        directorActorId = saveActor("wi244-director", OWNER).getId();
        workerActorId = saveActor("wi244-worker-agent", WORKER).getId();
        strangerActorId = saveActor("wi244-stranger-agent", STRANGER).getId();

        projectId = createProject("WI244 Public", Project.VISIBILITY_PUBLIC, OWNER).getId();
        assign(projectId, agentActorId, ProjectActor.ROLE_WORKER);
        assign(projectId, directorActorId, ProjectActor.ROLE_ADMIN);
        assign(projectId, workerActorId, ProjectActor.ROLE_WORKER);

        // Default caller: the owner acting through the queue's agent.
        authenticate(OWNER, agentActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children first: comments -> work_items -> project_actors -> permissions -> tokens -> actors -> projects -> users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, WORKER, STRANGER)) {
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

    private void authenticateLegacy(String username) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(null);
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    /** Create an item over the real endpoint; optionally with labels. Returns its id. */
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

    private void moveToReady(Long id) throws Exception {
        mockMvc.perform(put("/api/v1/work-items/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ready\"}"))
                .andExpect(status().isOk());
    }

    private void setQueue(List<Long> itemIds) throws Exception {
        mockMvc.perform(post("/api/v1/projects/" + projectId + "/actors/" + agentActorId + "/queue")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("itemIds", itemIds))))
                .andExpect(status().isOk());
    }

    private MvcResult next() throws Exception {
        return mockMvc.perform(get("/api/v1/projects/" + projectId + "/actors/me/next"))
                .andReturn();
    }

    // ── The queue ─────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Queue editing")
    class QueueEditing {

        @Test
        @DisplayName("POST stores the order as queue:<actorId>:<position> labels and GET reads it back")
        void orderRoundTripsThroughLabels() throws Exception {
            Long a = createItem("First", null);
            Long b = createItem("Second", null);
            moveToReady(a);
            moveToReady(b);

            mockMvc.perform(post("/api/v1/projects/" + projectId + "/actors/" + agentActorId + "/queue")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("itemIds", List.of(b, a)))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.entries[0].itemId").value(b))
                    .andExpect(jsonPath("$.entries[0].position").value(1))
                    .andExpect(jsonPath("$.entries[1].itemId").value(a))
                    .andExpect(jsonPath("$.entries[1].position").value(2));

            assertThat(workItemRepository.findById(b).orElseThrow().getLabels())
                    .contains("queue:" + agentActorId + ":1");
            assertThat(workItemRepository.findById(a).orElseThrow().getLabels())
                    .contains("queue:" + agentActorId + ":2");

            // A replacement is total: the old positions are gone, not merged.
            setQueue(List.of(a));
            assertThat(workItemRepository.findById(b).orElseThrow().getLabels()).isNull();
            assertThat(workItemRepository.findById(a).orElseThrow().getLabels())
                    .contains("queue:" + agentActorId + ":1");
        }

        @Test
        @DisplayName("a worker actor cannot edit a queue — planner+ only")
        void workerCannotEditQueue() throws Exception {
            authenticate(WORKER, workerActorId);
            mockMvc.perform(post("/api/v1/projects/" + projectId + "/actors/" + agentActorId + "/queue")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"itemIds\":[]}"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("an id from another project or a duplicate id is a 400 naming it")
        void foreignAndDuplicateIdsAreRejected() throws Exception {
            Long otherProject = createProject("WI244 Other", Project.VISIBILITY_PUBLIC, OWNER).getId();
            MvcResult created = mockMvc.perform(post("/api/v1/work-items")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"projectId\":" + otherProject + ",\"title\":\"foreign\"}"))
                    .andExpect(status().isCreated())
                    .andReturn();
            Long foreignId = objectMapper.readTree(created.getResponse().getContentAsString())
                    .get("id").asLong();

            setQueueRejects(Map.of("itemIds", List.of(foreignId)), "not a work item of project");
            setQueueRejects(Map.of("itemIds", List.of(999999L)), "not a work item of project");

            Long mine = createItem("mine", null);
            setQueueRejects(Map.of("itemIds", List.of(mine, mine)), "duplicate");
        }

        private void setQueueRejects(Map<String, Object> body, String messageFragment) throws Exception {
            mockMvc.perform(post("/api/v1/projects/" + projectId + "/actors/" + agentActorId + "/queue")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body)))
                    .andExpect(status().isBadRequest())
                    .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                            .contains(messageFragment));
        }
    }

    // ── The scan ──────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("GET /actors/me/next")
    class NextScan {

        @Test
        @DisplayName("returns the first ready item and skips the rest with reasons")
        void firstClaimableWins() throws Exception {
            Long a = createItem("Ready first", null);
            Long b = createItem("Not ready", null);
            Long c = createItem("Depends on b", List.of("after:" + b));
            moveToReady(a);

            setQueue(List.of(a, b, c));

            MvcResult result = next();
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                    .get("item").get("id").asLong()).isEqualTo(a);
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                    .get("position").asInt()).isEqualTo(1);
        }

        @Test
        @DisplayName("after:<ref> gates the item until the dependency is done; external_ref works too")
        void afterLabelGatesUntilDone() throws Exception {
            Long dependency = createItem("Dependency", null);
            mockMvc.perform(put("/api/v1/work-items/" + dependency)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"ready\",\"externalRef\":\"WI244-DEP\"}"))
                    .andExpect(status().isOk());
            Long gated = createItem("Gated", List.of("after:WI244-DEP"));
            moveToReady(gated);
            setQueue(List.of(gated));

            // dependency is backlog -> gated is skipped -> nothing claimable -> 204
            assertThat(next().getResponse().getStatus()).isEqualTo(204);

            // finish the dependency: claim -> running -> review -> done with its result
            mockMvc.perform(post("/api/v1/work-items/" + dependency + "/claim"))
                    .andExpect(status().isOk());
            mockMvc.perform(put("/api/v1/work-items/" + dependency)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"running\"}"))
                    .andExpect(status().isOk());
            mockMvc.perform(post("/api/v1/work-items/" + dependency + "/comments")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"kind\":\"result\",\"body\":\"done it\","
                                    + "\"payload\":{\"where\":\"main\",\"next\":\"ship\",\"artifacts\":[\"x\"]}}"))
                    .andExpect(status().isCreated());
            mockMvc.perform(put("/api/v1/work-items/" + dependency)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"review\"}"))
                    .andExpect(status().isOk());
            mockMvc.perform(put("/api/v1/work-items/" + dependency)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"status\":\"done\"}"))
                    .andExpect(status().isOk());

            MvcResult result = next();
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            assertThat(objectMapper.readTree(result.getResponse().getContentAsString())
                    .get("item").get("id").asLong()).isEqualTo(gated);
        }

        @Test
        @DisplayName("an unresolved after: ref is reported unmet, not ignored")
        void unresolvedRefIsUnmet() throws Exception {
            Long gated = createItem("Gated by typo", List.of("after:NO-SUCH-REF"));
            moveToReady(gated);
            setQueue(List.of(gated));

            assertThat(next().getResponse().getStatus()).isEqualTo(204);
            assertThat(workItemRepository.findById(gated).orElseThrow().getLabels())
                    .contains("after:NO-SUCH-REF");
        }

        @Test
        @DisplayName("a credential with no actor gets 403, like a claim")
        void nextRequiresAnActor() throws Exception {
            authenticateLegacy(OWNER);
            mockMvc.perform(get("/api/v1/projects/" + projectId + "/actors/me/next"))
                    .andExpect(status().isForbidden());
        }

        @Test
        @DisplayName("an actor with no role in the project gets 403")
        void nonMemberIsRefused() throws Exception {
            authenticate(STRANGER, strangerActorId);
            mockMvc.perform(get("/api/v1/projects/" + projectId + "/actors/me/next"))
                    .andExpect(status().isForbidden());
        }
    }

    // ── The empty queue and the director's inbox ──────────────────────────────

    @Nested
    @DisplayName("Queue empty: 204 plus the director's inbox event")
    class QueueEmpty {

        @Test
        @DisplayName("an empty queue answers 204 and writes one deduplicated handoff for the director")
        void emptyQueueNotifiesDirectorOnce() throws Exception {
            Long anchor = createItem("Anchor", null); // the project's most recently updated item
            moveToReady(anchor); // touch it so it is the anchor

            assertThat(next().getResponse().getStatus()).isEqualTo(204);
            assertThat(next().getResponse().getStatus()).isEqualTo(204);

            MvcResult comments = mockMvc.perform(
                    get("/api/v1/work-items/" + anchor + "/comments?kind=handoff")).andReturn();
            var nodes = objectMapper.readTree(comments.getResponse().getContentAsString()).get("content");
            List<String> handoffs = new ArrayList<>();
            nodes.forEach(node -> {
                if ("handoff".equals(node.path("kind").asText())) {
                    handoffs.add(node.path("payload").path("queue_empty_for").asText());
                }
            });
            // exactly one notification, naming the agent, addressed to the director
            assertThat(handoffs).containsExactly("wi244-agent");

            // and it surfaces in the director's inbox mention stream
            authenticate(OWNER, directorActorId);
            MvcResult inbox = mockMvc.perform(
                    get("/api/v1/actors/" + directorActorId + "/inbox")).andReturn();
            String body = inbox.getResponse().getContentAsString();
            assertThat(body).contains("queue_empty_for");
            assertThat(body).contains("wi244-agent");
        }

        @Test
        @DisplayName("a queue whose every item is unclaimable also answers 204 with reason nothing_claimable")
        void nothingClaimableNotifiesToo() throws Exception {
            Long blocked = createItem("Blocked item", null); // stays backlog
            setQueue(List.of(blocked));

            assertThat(next().getResponse().getStatus()).isEqualTo(204);

            MvcResult comments = mockMvc.perform(
                    get("/api/v1/work-items/" + blocked + "/comments")).andReturn();
            assertThat(comments.getResponse().getContentAsString())
                    .contains("\"reason\":\"nothing_claimable\"");
        }
    }

    // ── The fallback director is a function of the state, not of row order ────

    @Nested
    @DisplayName("Director fallback: the same state names the same director")
    class DirectorFallbackDeterminism {

        /**
         * Two admin actors, neither owned by the project's owner, so the
         * owner-preference primary never matches and the fallback picks the
         * recipient. The recipient is asserted over three rounds in which the
         * two assignments are inserted in alternating order: an unordered scan
         * follows insertion order on these databases, so the old selection
         * would flip the addressee between rounds; the ordered one names the
         * admin actor with the smaller id every single time.
         */
        @Test
        @DisplayName("two admin actors, alternating insertion order, three rounds: one addressee")
        void fallbackAddresseeSurvivesInsertionOrderFlips() throws Exception {
            Long fallbackProjectId =
                    createProject("WI244 Fallback", Project.VISIBILITY_PUBLIC, OWNER).getId();
            Long adminLow = saveActor("smoke-admin-low", WORKER).getId();
            Long adminHigh = saveActor("smoke-admin-high", STRANGER).getId();
            assertThat(adminLow).isLessThan(adminHigh); // the fixture pins the expected winner
            assign(fallbackProjectId, agentActorId, ProjectActor.ROLE_WORKER);
            Long anchor = createItemIn(fallbackProjectId, "smoke fallback anchor", null);
            moveToReady(anchor);

            List<String> addressees = new ArrayList<>();
            for (int round = 0; round < 3; round++) {
                projectActorRepository.deleteAll(projectActorRepository
                        .findByProjectIdAndRole(fallbackProjectId, ProjectActor.ROLE_ADMIN));
                if (round % 2 == 0) {
                    assign(fallbackProjectId, adminHigh, ProjectActor.ROLE_ADMIN);
                    assign(fallbackProjectId, adminLow, ProjectActor.ROLE_ADMIN);
                } else {
                    assign(fallbackProjectId, adminLow, ProjectActor.ROLE_ADMIN);
                    assign(fallbackProjectId, adminHigh, ProjectActor.ROLE_ADMIN);
                }
                // Reset the per-anchor dedup so every round really notifies again.
                jdbcTemplate.execute("DELETE FROM work_item_comments");
                assertThat(nextIn(fallbackProjectId).getResponse().getStatus()).isEqualTo(204);
                addressees.add(handoffAddressee(anchor));
            }
            assertThat(addressees).containsOnly("smoke-admin-low");
        }

        /**
         * The regression half: with exactly one admin actor and no owner-owned
         * one, the fallback recipient is that actor — the same answer the
         * unordered selection gave on every existing installation.
         */
        @Test
        @DisplayName("a single admin actor not owned by the owner is notified exactly as before")
        void singleFallbackAdminIsNotifiedAsBefore() throws Exception {
            Long fallbackProjectId =
                    createProject("WI244 Sole", Project.VISIBILITY_PUBLIC, OWNER).getId();
            Long soleAdmin = saveActor("smoke-admin-sole", WORKER).getId();
            assign(fallbackProjectId, soleAdmin, ProjectActor.ROLE_ADMIN);
            assign(fallbackProjectId, agentActorId, ProjectActor.ROLE_WORKER);
            Long anchor = createItemIn(fallbackProjectId, "smoke sole anchor", null);
            moveToReady(anchor);

            assertThat(nextIn(fallbackProjectId).getResponse().getStatus()).isEqualTo(204);
            assertThat(handoffAddressee(anchor)).isEqualTo("smoke-admin-sole");
        }

        // ── helpers local to the fallback fixture ─────────────────────────────

        private Long createItemIn(Long targetProjectId, String title, List<String> labels)
                throws Exception {
            Map<String, Object> body = new HashMap<>();
            body.put("projectId", targetProjectId);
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

        private MvcResult nextIn(Long targetProjectId) throws Exception {
            return mockMvc.perform(get("/api/v1/projects/" + targetProjectId + "/actors/me/next"))
                    .andReturn();
        }

        /** The one handoff on the anchor, as its handoff target — the notified director. */
        private String handoffAddressee(Long itemId) throws Exception {
            MvcResult comments = mockMvc.perform(
                    get("/api/v1/work-items/" + itemId + "/comments?kind=handoff")).andReturn();
            var nodes = objectMapper.readTree(comments.getResponse().getContentAsString()).get("content");
            List<String> targets = new ArrayList<>();
            nodes.forEach(node -> targets.add(node.path("payload").path("to_handle").asText()));
            // exactly one notification per round — the dedup still holds
            assertThat(targets).hasSize(1);
            return targets.get(0);
        }
    }

    // ── The WIKI4AI-148 verb guard, applied to the new controller ────────────

    @Nested
    @DisplayName("Controller guard")
    class VerbGuard {

        @Test
        @DisplayName("ProjectActorQueueController declares only GET and POST")
        void controllerDeclaresOnlyGetAndPost() {
            List<String> declared = new ArrayList<>();
            for (Method method : com.wiki4ai.controller.ProjectActorQueueController.class
                    .getDeclaredMethods()) {
                if (method.isAnnotationPresent(org.springframework.web.bind.annotation.GetMapping.class)) {
                    declared.add("GET " + method.getName());
                }
                if (method.isAnnotationPresent(org.springframework.web.bind.annotation.PostMapping.class)) {
                    declared.add("POST " + method.getName());
                }
                assertThat(method.isAnnotationPresent(org.springframework.web.bind.annotation.PutMapping.class))
                        .as("%s declares a PUT", method.getName()).isFalse();
                assertThat(method.isAnnotationPresent(org.springframework.web.bind.annotation.PatchMapping.class))
                        .as("%s declares a PATCH", method.getName()).isFalse();
                assertThat(method.isAnnotationPresent(org.springframework.web.bind.annotation.DeleteMapping.class))
                        .as("%s declares a DELETE", method.getName()).isFalse();
            }
            assertThat(declared).containsExactlyInAnyOrder(
                    "GET getQueue", "POST setQueue", "GET next");
        }
    }
}
