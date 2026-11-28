package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.ProjectDTO;
import com.wiki4ai.external.live.ExternalHttpTransport;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.ProjectExternalStatusMapping;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectExternalStatusMappingRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.service.ExternalSyncService;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-237 follow-up: the additive unbind of {@code externalRef} over REST.
 *
 * <p>The gap this pins: {@code PUT /work-items/{id}} could set a binding but
 * never release one — {@code externalRef} null means "keep" and a blank string
 * is a 400 — so a wrong Jira/GitHub link could not be undone by anyone, on any
 * surface. The fix is an explicit extra signal ({@code clearExternalRef=true});
 * the old semantics are asserted here UNCHANGED, in the same class, so a later
 * "simplification" that overloads null or blank fails a test instead of a user.
 *
 * <p>The consistency half is the card's enforcement: after the unbind the item
 * is gone from the drift surface, and the sync loop (231 MR3) writes zero
 * tracker calls for it — proven by counting transport interactions, before and
 * after, on the same item. And the unbind itself never writes to the tracker:
 * unlinking is a wiki4ai-side decision about a local column.
 *
 * <p>The seam faked is the 231 HTTP transport only (same pattern as
 * {@code WorkItemExternalCreateIntegrationTest}); the tracker host is
 * {@code .invalid} and no socket opens.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "wiki4ai.external.jira.base-url=https://smoke.tracker.invalid",
        "wiki4ai.external.jira.token=smoke-jira-token-7731",
        "wiki4ai.external.jira.email=",
})
@DisplayName("WIKI4AI-237+: unbind externalRef — aditívny signál, stará sémantika strážená")
class WorkItemExternalUnbindIntegrationTest {

    private static final String OWNER = "wi237u-owner";
    private static final String ISSUE_URL = "https://smoke.tracker.invalid/rest/api/3/issue/SMOKE-1";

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
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    @Autowired private ProjectService projectService;
    @Autowired private ExternalSyncService syncService;

    /** The 231 transport: the only thing between wiki4ai and a tracker. */
    @MockBean private ExternalHttpTransport transport;

    private Long projectId;
    private Long plannerActorId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        plannerActorId = saveActor("wi237u-planner", OWNER).getId();
        projectId = createProject("WI237U Public", Project.VISIBILITY_PUBLIC, OWNER).getId();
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

    /** The binding is seeded through the repository — the PUT door is the subject. */
    private void bindRef(Long itemId, String ref) {
        workItemRepository.findById(itemId).ifPresent(item -> {
            item.setExternalRef(ref);
            workItemRepository.save(item);
        });
    }

    private String refOf(Long itemId) {
        return workItemRepository.findById(itemId).orElseThrow().getExternalRef();
    }

    private void putJson(Long itemId, String json) throws Exception {
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk());
    }

    /** Event names on the item's timeline page — parsed, not JsonPath-filtered. */
    private List<String> eventNames(MvcResult result) throws Exception {
        List<String> names = new java.util.ArrayList<>();
        objectMapper.readTree(result.getResponse().getContentAsString())
                .path("content").forEach(node -> names.add(node.path("event").asText()));
        return names;
    }

    // ── The unbind itself ─────────────────────────────────────────────────────

    @Test
    @DisplayName("200: clearExternalRef=true uvoľní väzbu — stĺpec je null")
    void unbindReleasesTheRef() throws Exception {
        Long itemId = createItem("Bound by mistake");
        bindRef(itemId, "SMOKE-1");

        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clearExternalRef\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.externalRef").value(nullValue()));

        assertThat(refOf(itemId)).isNull();
    }

    @Test
    @DisplayName("D-85: externalRef null = keep — request bez signálu sa nespráva inak")
    void nullStillMeansKeep() throws Exception {
        Long itemId = createItem("Keep my link");
        bindRef(itemId, "SMOKE-1");

        putJson(itemId, "{\"title\":\"Keep my link, renamed\"}");
        assertThat(refOf(itemId)).isEqualTo("SMOKE-1");

        // An explicit false is a no-op too — the signal only ever adds a door.
        putJson(itemId, "{\"clearExternalRef\":false}");
        assertThat(refOf(itemId)).isEqualTo("SMOKE-1");
    }

    @Test
    @DisplayName("D-85: prázdny reťazec zostáva 400 — clear sa nedosahuje cez externalRef"
            + " a empty-string sémantika sa neprelomila")
    void blankRefIsStillFourHundred() throws Exception {
        Long itemId = createItem("Blank stays refused");
        bindRef(itemId, "SMOKE-1");

        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("must not be blank")));

        assertThat(refOf(itemId)).isEqualTo("SMOKE-1");
    }

    @Test
    @DisplayName("400: nastaviť a zrušiť v jednom requeste — jeden stĺpec, dve budúcnosti, zamietnuté"
            + " skôr, než sa niečo zmení")
    void setAndClearTogetherIsRefused() throws Exception {
        Long itemId = createItem("Contradictory request");
        bindRef(itemId, "SMOKE-1");

        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"externalRef\":\"SMOKE-9\",\"clearExternalRef\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("clearExternalRef")));

        assertThat(refOf(itemId)).isEqualTo("SMOKE-1");
    }

    @Test
    @DisplayName("400: clearExternalRef na POST — item bez väzby nemá čo uvoľniť")
    void clearOnCreateIsRefused() throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("projectId", projectId);
        payload.put("title", "Clear on create");
        payload.put("clearExternalRef", true);

        mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("clearExternalRef")));
    }

    @Test
    @DisplayName("Unbind neviazaného itemu: 200, žiadny external_unbound event — fact, nie request")
    void unbindOfUnboundItemRecordsNothing() throws Exception {
        Long itemId = createItem("Never bound");

        putJson(itemId, "{\"clearExternalRef\":true}");

        MvcResult events = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/events"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(eventNames(events)).doesNotContain("external_unbound");
    }

    // ── The unbind never writes to the tracker ────────────────────────────────

    @Test
    @DisplayName("Samotné zrušenie nenapíše do trackera ani znak — transport sa nedotkne")
    void unbindWritesNothingToTheTracker() throws Exception {
        Long itemId = createItem("Unlink only here");
        bindRef(itemId, "SMOKE-1");

        putJson(itemId, "{\"clearExternalRef\":true}");

        verifyNoInteractions(transport);
    }

    // ── Enforced consistency: drift surface and the sync loop ─────────────────

    @Test
    @DisplayName("Po unbind item zmizne z external-drift; external-mappings (config projektu)"
            + " sa nezmení — item v ňom nie je a nikdy nebol")
    void unboundItemLeavesTheDriftSurface() throws Exception {
        Long itemId = createItem("Drift once, never again");
        bindRef(itemId, "SMOKE-1");

        // Bound: exactly one drift row names the item (the unseeded transport
        // answers 404 — an ISSUE_NOT_FOUND row is still a row; nothing is silent).
        mockMvc.perform(get("/api/v1/projects/" + projectId + "/external-drift?source=jira"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].workItemId").value(itemId))
                .andExpect(jsonPath("$[0].externalRef").value("SMOKE-1"));

        String mappingsBefore = mockMvc.perform(
                        get("/api/v1/projects/" + projectId + "/external-mappings"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(mappingsBefore).doesNotContain("SMOKE-1");

        putJson(itemId, "{\"clearExternalRef\":true}");

        // Unbound: zero rows — and the tracker was not even asked about it.
        reset(transport);
        mockMvc.perform(get("/api/v1/projects/" + projectId + "/external-drift?source=jira"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        verifyNoInteractions(transport);

        String mappingsAfter = mockMvc.perform(
                        get("/api/v1/projects/" + projectId + "/external-mappings"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(mappingsAfter).isEqualTo(mappingsBefore);
    }

    @Test
    @DisplayName("Sync loop: pred unbind napíše, po unbind napíše 0-krát — počítané na transporte")
    void syncLoopWritesZeroAfterUnbind() throws Exception {
        mappingRepository.save(ProjectExternalStatusMapping.builder()
                .projectId(projectId).source("jira").wikiStatus("done")
                .externalStatus("Hotovo")
                .createdAt(java.time.LocalDateTime.now())
                .updatedAt(java.time.LocalDateTime.now()).build());
        Long itemId = createItem("Done and bound");
        workItemRepository.findById(itemId).ifPresent(item -> {
            item.setExternalRef("SMOKE-1");
            item.setStatus(WorkItem.STATUS_DONE);
            workItemRepository.save(item);
        });
        when(transport.get(eq(ISSUE_URL), any()))
                .thenReturn("{\"fields\":{\"status\":{\"name\":\"In Progress\"},\"summary\":\"demo\"}}");
        when(transport.get(eq(ISSUE_URL + "/transitions"), any()))
                .thenReturn("{\"transitions\":[{\"id\":\"41\",\"to\":{\"name\":\"Hotovo\"}}]}");

        // Before: the loop addresses the bound item and writes to the tracker.
        List<ExternalSyncService.ExternalSyncOutcome> before = syncService.syncDoneItems();
        assertThat(before).anySatisfy(row -> {
            assertThat(row.workItemId()).isEqualTo(itemId);
            assertThat(row.externalRef()).isEqualTo("SMOKE-1");
        });
        verify(transport).post(eq(ISSUE_URL + "/transitions"), any(), anyString());

        // Unbind, then the same loop over the same item: zero write calls.
        putJson(itemId, "{\"clearExternalRef\":true}");
        reset(transport);
        List<ExternalSyncService.ExternalSyncOutcome> after = syncService.syncDoneItems();
        assertThat(after).noneSatisfy(row -> assertThat(row.workItemId()).isEqualTo(itemId));
        verify(transport, never()).post(anyString(), any(), anyString());
        verify(transport, never()).put(anyString(), any(), anyString());
        verifyNoInteractions(transport);
    }

    // ── Audit trail ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("Audit: external_unbound menuje odstrihnutý ref; komentár — len ten, čo main píše pri akejkoľvek úprave")
    void unbindLeavesAnAuditEventAndNoOwnComment() throws Exception {
        Long itemId = createItem("Cut leaves a trace");
        bindRef(itemId, "SMOKE-1");

        int commentsBefore = commentCount(itemId);

        putJson(itemId, "{\"clearExternalRef\":true}");

        MvcResult events = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/events"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(eventNames(events)).contains("external_unbound");
        assertThat(events.getResponse().getContentAsString())
                .contains("released_ref").contains("SMOKE-1");

        // Since 237 §3 an edit of a tracked field writes main's automatic note
        // comment — an unbind is such an edit, and that note is main's behavior,
        // not mine. What this change must not do is add a comment of its own:
        // the thread delta here equals the delta of a plain title edit.
        int unbindDelta = commentCount(itemId) - commentsBefore;
        Long other = createItem("Plain edit");
        int otherBefore = commentCount(other);
        putJson(other, "{\"title\":\"Plain edit, renamed\"}");
        assertThat(commentCount(other) - otherBefore).isEqualTo(unbindDelta);
    }

    private int commentCount(Long itemId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("totalElements").asInt();
    }
}
