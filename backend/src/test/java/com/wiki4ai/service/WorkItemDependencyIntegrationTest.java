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
 * Integration tests for native dependencies and campaigns (WIKI4AI-236).
 * <p>
 * The card's acceptance, in executable form: an item with an unmet dependency
 * cannot enter {@code ready} and cannot be claimed (409 naming the blockers);
 * a cycle is refused (409); campaign B opens by itself once every item of
 * campaign A is finished — no release write happens anywhere; and an item with
 * no dependencies and no campaign membership behaves exactly as it did before
 * this feature existed (the WIKI4AI-244 regression guard).
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class WorkItemDependencyIntegrationTest {

    private static final String OWNER = "wi236-owner";
    private static final String WORKER = "wi236-worker";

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

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        saveUser(WORKER, Role.USER);
        plannerActorId = saveActor("wi236-planner", OWNER).getId();
        workerActorId = saveActor("wi236-worker-agent", WORKER).getId();
        projectId = projectService.createProject(
                ProjectCreateDTO.builder().name("WI236 Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), OWNER).getId();
        assign(projectId, plannerActorId, ProjectActor.ROLE_PLANNER);
        assign(projectId, workerActorId, ProjectActor.ROLE_WORKER);
        authenticate(OWNER, plannerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children first: campaign rows -> dependencies -> comments -> items -> rest. */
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

    private void setStatus(Long itemId, String status) throws Exception {
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", status))))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isOk());
    }

    private void cancel(Long itemId) throws Exception {
        setStatus(itemId, "cancelled");
    }

    private Long addDependency(Long itemId, Long dependsOnId) throws Exception {
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOn", List.of(dependsOnId)))))
                .andExpect(status().isOk());
        return dependsOnId;
    }

    private Long createCampaign(String name) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/campaigns")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", name))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    // ── Acceptance: unmet dependency blocks ready AND claim ───────────────────

    @Test
    @DisplayName("Úloha s nesplnenou závislosťou sa nedá dať do ready ani claimnúť (409 s výpisom blokujúcich)")
    void unmetDependencyBlocksReadyAndClaim() throws Exception {
        Long gate = createItem("WI236 gate");
        Long waiting = createItem("WI236 waiting");
        addDependency(waiting, gate);

        // ready is refused, and the message names the blocker by id and title.
        mockMvc.perform(put("/api/v1/work-items/" + waiting)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "ready"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("DEPENDENCY_BLOCKED")))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("WI236 gate")));
        assertThat(workItemRepository.findById(waiting).orElseThrow().getStatus())
                .isEqualTo("backlog");

        // Even an item that reached 'ready' before the dependency existed cannot
        // be claimed while the gate is shut: put it ready first, then depend.
        Long gate2 = createItem("WI236 gate2");
        Long early = createItem("WI236 early");
        setStatus(early, "ready");
        addDependency(early, gate2);
        mockMvc.perform(post("/api/v1/work-items/" + early + "/claim"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("DEPENDENCY_BLOCKED")));
        assertThat(workItemRepository.findById(early).orElseThrow().getStatus())
                .isEqualTo("ready"); // claim refused, state untouched
    }

    @Test
    @DisplayName("Splnená závislosť (done/cancelled) bránu otvorí — ready aj claim prejdú")
    void satisfiedDependencyOpensTheGate() throws Exception {
        Long gate = createItem("WI236 gate-open");
        Long waiting = createItem("WI236 waiting-open");
        addDependency(waiting, gate);
        cancel(gate); // cancelled satisfies, same vocabulary as after: of 244

        setStatus(waiting, "ready");
        mockMvc.perform(post("/api/v1/work-items/" + waiting + "/claim"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("Cyklus závislostí → 409 DEPENDENCY_CYCLE; závislosť na sebe → 400")
    void cyclesAreRefused() throws Exception {
        Long a = createItem("WI236 cycle-a");
        Long b = createItem("WI236 cycle-b");
        addDependency(a, b);
        mockMvc.perform(post("/api/v1/work-items/" + b + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOn", List.of(a)))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("DEPENDENCY_CYCLE")));
        mockMvc.perform(post("/api/v1/work-items/" + a + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOn", List.of(a)))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Kampaň B sa sama uvoľní po dokončení kampane A — bez zápisu o uvoľnení")
    void campaignBReleasesWhenCampaignADone() throws Exception {
        Long campaignA = createCampaign("wi236-campaign-a");
        Long campaignB = createCampaign("wi236-campaign-b");
        mockMvc.perform(post("/api/v1/campaigns/" + campaignB + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("dependsOnCampaignId", campaignA))))
                .andExpect(status().isOk());

        Long itemOfA = createItem("WI236 item-of-A");
        Long itemOfB = createItem("WI236 item-of-B");
        mockMvc.perform(post("/api/v1/campaigns/" + campaignA + "/items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("workItemId", itemOfA))))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/campaigns/" + campaignB + "/items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("workItemId", itemOfB))))
                .andExpect(status().isOk());

        // B waits: its item cannot reach ready while A has an unfinished item.
        mockMvc.perform(put("/api/v1/work-items/" + itemOfB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "ready"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("wi236-campaign-a")));

        // Finish A's only item. Nothing writes a "release" — the next read opens B.
        cancel(itemOfA);
        setStatus(itemOfB, "ready");
        mockMvc.perform(get("/api/v1/campaigns/" + campaignB))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.done").value(false));
        mockMvc.perform(get("/api/v1/campaigns/" + campaignA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.done").value(true));
    }

    @Test
    @DisplayName("Cyklus kampaní → 409 DEPENDENCY_CYCLE")
    void campaignCyclesAreRefused() throws Exception {
        Long a = createCampaign("wi236-cycle-a");
        Long b = createCampaign("wi236-cycle-b");
        mockMvc.perform(post("/api/v1/campaigns/" + a + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOnCampaignId", b))))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/campaigns/" + b + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOnCampaignId", a))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("DEPENDENCY_CYCLE")));
    }

    @Test
    @DisplayName("Položka bez závislostí a bez kampane sa správa presne ako pred 236 (244 guard)")
    void plainItemBehavesAsBefore() throws Exception {
        Long plain = createItem("WI236 plain");
        mockMvc.perform(get("/api/v1/work-items/" + plain + "/dependencies"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dependsOn").isEmpty())
                .andExpect(jsonPath("$.campaignIds").isEmpty())
                .andExpect(jsonPath("$.campaignBlockers").isEmpty());
        setStatus(plain, "ready");
        mockMvc.perform(post("/api/v1/work-items/" + plain + "/claim"))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("me/next (244) nesiahne po položke, ktorú by claim odmietol — natívny dôvod v skipped[]")
    void nextScanReportsNativeBlockers() throws Exception {
        Long gate = createItem("WI236 next-gate");
        Long waiting = createItem("WI236 next-waiting");
        setStatus(waiting, "ready"); // ready BEFORE the gate existed is fine; the scan still skips
        addDependency(waiting, gate);

        mockMvc.perform(post("/api/v1/projects/" + projectId + "/actors/" + plannerActorId + "/queue")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("itemIds", List.of(waiting)))))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/projects/" + projectId + "/actors/me/next"))
                .andExpect(status().isNoContent()); // nothing claimable -> 204
        assertThat(workItemRepository.findById(waiting).orElseThrow().getStatus())
                .isEqualTo("ready");
    }

    @Test
    @DisplayName("Závislosť nastavuje len owner/ADMIN/planner+ — worker → 403")
    void onlyDirectorsSetDependencies() throws Exception {
        Long a = createItem("WI236 acl-a");
        Long b = createItem("WI236 acl-b");
        authenticate(WORKER, workerActorId);
        mockMvc.perform(post("/api/v1/work-items/" + a + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOn", List.of(b)))))
                .andExpect(status().isForbidden());
    }
}
