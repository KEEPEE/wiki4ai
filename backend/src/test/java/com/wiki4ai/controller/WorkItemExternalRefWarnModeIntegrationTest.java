package com.wiki4ai.controller;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import com.wiki4ai.service.WorkItemService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-255, the default half: {@code wiki4ai.external-ref.validation=warn}.
 *
 * <p>The write path now ASKS the grammar question (231's {@code ExternalRefSyntax})
 * on POST/PUT, but in the default mode the answer changes nothing a client sees:
 * an unmappable ref is still accepted with 200/201, exactly as main behaves today —
 * four such refs live in prod data, and flipping them to 400 overnight is the
 * non-additive change D-100 keeps behind a review. What warn adds is a WARN log
 * naming the ref, and the drift row that 231 MR3 already promised stays the surface.
 *
 * <p>The seam faked is the 231 HTTP transport only (same pattern as
 * {@code WorkItemExternalUnbindIntegrationTest}); the tracker host is
 * {@code .invalid} and no socket opens. An unmappable ref never reaches the
 * transport at all — the drift row is named from the grammar alone.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "wiki4ai.external.jira.base-url=https://smoke.tracker.invalid",
        "wiki4ai.external.jira.token=smoke-jira-token-7731",
        "wiki4ai.external.jira.email=",
})
@DisplayName("WIKI4AI-255 warn (default): neplatný ref prijme, menuje v logu, drift riadok zostáva")
class WorkItemExternalRefWarnModeIntegrationTest {

    private static final String OWNER = "wi255w-owner";
    /** Outside both grammars — the exact shape main accepts today and dev-smoke SKIPs on. */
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

    /** The 231 transport: the only thing between wiki4ai and a tracker. */
    @MockBean private ExternalHttpTransport transport;

    private Long projectId;
    private Long plannerActorId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        plannerActorId = saveActor("wi255w-planner", OWNER).getId();
        projectId = createProject("WI255W Public", Project.VISIBILITY_PUBLIC, OWNER).getId();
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

    // ── warn: the client-visible contract is main's contract ─────────────────

    @Test
    @DisplayName("AC1 PUT: neplatný ref prejde 200 a uloží sa — ako dnes (default warn)")
    void warnModeStillAcceptsAnUnmappableRefOnPut() throws Exception {
        Long itemId = createItem("Free-form link");

        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"" + BAD_REF + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalRef").value(BAD_REF));

        assertThat(refOf(itemId)).isEqualTo(BAD_REF);
    }

    @Test
    @DisplayName("AC1 POST: neplatný ref pri create prejde 201 — žiadny existujúci klient sa nepokazí")
    void warnModeStillAcceptsAnUnmappableRefOnCreate() throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("projectId", projectId);
        payload.put("title", "Born with a loose link");
        payload.put("externalRef", BAD_REF);

        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        Long itemId = objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
        assertThat(refOf(itemId)).isEqualTo(BAD_REF);
    }

    @Test
    @DisplayName("AC1 log: WARN menuje ref a UNMAPPABLE_REF — nie hodnoty citlivých dát")
    void warnModeLogsTheRefByName() throws Exception {
        Logger serviceLogger = (Logger) LoggerFactory.getLogger(WorkItemService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        serviceLogger.addAppender(appender);
        try {
            Long itemId = createItem("Logged, not rejected");
            mockMvc.perform(put("/api/v1/work-items/" + itemId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"externalRef\":\"" + BAD_REF + "\"}"))
                    .andExpect(status().isOk());

            assertThat(appender.list)
                    .anyMatch(event -> event.getLevel() == Level.WARN
                            && event.getFormattedMessage().contains("UNMAPPABLE_REF")
                            && event.getFormattedMessage().contains(BAD_REF));
        } finally {
            serviceLogger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("AC1 drift: neplatný ref je riadok UNMAPPABLE_REF v GET external-drift — transport sa nedotázal")
    void warnModeRefSurfacesAsDriftRow() throws Exception {
        Long itemId = createItem("Named by the drift surface");
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"" + BAD_REF + "\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/projects/" + projectId + "/external-drift?source=jira"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].workItemId").value(itemId))
                .andExpect(jsonPath("$[0].externalRef").value(BAD_REF))
                .andExpect(jsonPath("$[0].outcome").value("UNMAPPABLE_REF"));

        // The row is named from the grammar alone — the tracker was never asked.
        verifyNoInteractions(transport);
    }

    // ── what does NOT change (D-85 + the 237/231 regression floor) ───────────

    @Test
    @DisplayName("AC3 platný ref: PUT prejde a vráti sa presne — identické ako dnes")
    void validRefIsUntouched() throws Exception {
        Long itemId = createItem("Properly bound");
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"SMOKE-7\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalRef").value("SMOKE-7"));
        assertThat(refOf(itemId)).isEqualTo("SMOKE-7");

        // A valid ref is NOT an UNMAPPABLE_REF row (the unseeded transport answers
        // 404 — an ISSUE_NOT_FOUND row, still a row, still not a grammar miss).
        mockMvc.perform(get("/api/v1/projects/" + projectId + "/external-drift?source=jira"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].outcome").value("ISSUE_NOT_FOUND"));
    }

    @Test
    @DisplayName("AC4 prázdny ref ostáva 400 — stará sémantika sa nedotkla")
    void blankRefIsStillFourHundred() throws Exception {
        Long itemId = createItem("Blank stays refused");
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("blank")));
    }

    @Test
    @DisplayName("AC4 clearExternalRef=true stále maže a drift riadok zmizne")
    void clearStillClearsAndDriftDrops() throws Exception {
        Long itemId = createItem("Bound loosely, then released");
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"" + BAD_REF + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/projects/" + projectId + "/external-drift?source=jira"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));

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
