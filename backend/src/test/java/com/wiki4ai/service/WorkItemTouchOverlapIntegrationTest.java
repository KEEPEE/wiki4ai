package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.ProjectDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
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
 * Integration tests for declared touches and the overlap warning (WIKI4AI-220).
 *
 * <p>The card's acceptance in one sentence: two active items overlapping on
 * {@code api.rs} → BOTH holders get an {@code overlap} event naming the other.
 * The claim test below is that sentence, end to end: two actors, one project,
 * one shared file, two inboxes, and the claim response carrying the warning.</p>
 *
 * <p>Shape borrowed from {@code WorkItemClaimIntegrationTest}: MockMvc without
 * the filter chain, the authentication installed by hand in the exact shape the
 * JWT filter produces, and rule-5b row-level cleaning before and after every
 * test (children first).</p>
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class WorkItemTouchOverlapIntegrationTest {

    private static final String OWNER = "wi220_owner";
    private static final String API_RS = "backend/crates/node/src/api.rs";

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

    private Long ownerUserId;
    private Long actorA;
    private Long actorB;
    private Long projectA;
    private Long projectB;

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        ownerUserId = userIdOf(OWNER);
        actorA = saveActor("wi220-agent-a").getId();
        actorB = saveActor("wi220-agent-b").getId();
        projectA = createProject("WI220 Public A", OWNER);
        projectB = createProject("WI220 Public B", OWNER);

        authenticate(OWNER, actorA);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** children first: comments/events -> items -> project rows -> tokens -> actors -> projects -> users */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);
    }

    // ── fixtures ──────────────────────────────────────────────────────────────

    private User saveUser(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(role);
        return userRepository.save(user);
    }

    private Actor saveActor(String handle) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setOwnerUserId(ownerUserId);
        return actorRepository.save(actor);
    }

    private Long createProject(String name, String username) {
        ProjectDTO project = projectService.createProject(
                ProjectCreateDTO.builder().name(name).visibility(Project.VISIBILITY_PUBLIC).build(),
                username);
        return project.getId();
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

    /** Create an item over HTTP, optionally declaring touches; returns its id. */
    private Long createItem(String title, Long projectId, List<String> touches) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", projectId);
        body.put("title", title);
        if (touches != null) {
            body.put("touches", touches);
        }
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("id").asLong();
    }

    private void makeReady(Long id) throws Exception {
        mockMvc.perform(put("/api/v1/work-items/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ready\"}"))
                .andExpect(status().isOk());
    }

    /** Claim as the given actor; returns the parsed claim response. */
    private JsonNode claim(Long id, Long asActor) throws Exception {
        authenticate(OWNER, asActor);
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + id + "/claim")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode readInbox(Long actorId) throws Exception {
        authenticate(OWNER, actorId);
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + actorId + "/inbox"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    /** The 'overlap' events of one actor's events stream. */
    private List<JsonNode> overlapEvents(JsonNode inbox) {
        List<JsonNode> found = new ArrayList<>();
        inbox.get("items").forEach(node -> {
            if ("events".equals(node.get("stream").asText())
                    && "overlap".equals(node.get("kind").asText())) {
                found.add(node);
            }
        });
        return found;
    }

    // ── the card's acceptance ─────────────────────────────────────────────────

    @Test
    @DisplayName("AC: two active items overlapping on api.rs — both holders get an overlap event naming the other")
    void acceptanceBothHoldersLearn() throws Exception {
        Long itemA = createItem("Card A", projectA, List.of(API_RS));
        makeReady(itemA);
        claim(itemA, actorA);

        Long itemB = createItem("Card B", projectA, List.of(API_RS));
        makeReady(itemB);
        JsonNode claimB = claim(itemB, actorB);

        // the claimer sees the warning in the response it is holding...
        assertThat(claimB.get("overlapWarnings")).isNotNull();
        assertThat(claimB.get("overlapWarnings").toString())
                .contains("#" + itemA)
                .contains(API_RS);

        // ... and BOTH inboxes carry the event, each on its own item, naming the other.
        List<JsonNode> eventsA = overlapEvents(readInbox(actorA));
        assertThat(eventsA).hasSize(1);
        assertThat(eventsA.get(0).get("workItemId").asLong()).isEqualTo(itemA);
        assertThat(eventsA.get(0).get("payload").get("with_item_id").asLong()).isEqualTo(itemB);

        List<JsonNode> eventsB = overlapEvents(readInbox(actorB));
        assertThat(eventsB).hasSize(1);
        assertThat(eventsB.get(0).get("workItemId").asLong()).isEqualTo(itemB);
        assertThat(eventsB.get(0).get("payload").get("with_item_id").asLong()).isEqualTo(itemA);
    }

    @Test
    @DisplayName("a glob declared by one card overlaps a concrete path of another")
    void globOverlapsConcretePath() throws Exception {
        Long itemA = createItem("Broad A", projectA, List.of("backend/**"));
        makeReady(itemA);
        claim(itemA, actorA);

        Long itemB = createItem("Narrow B", projectA, List.of("backend/src/main/App.java"));
        makeReady(itemB);
        JsonNode claimB = claim(itemB, actorB);

        // the warning speaks from the claimer's side: its own entry first, the
        // other item's entry second — the pair is (mine ↔ theirs).
        assertThat(claimB.get("overlapWarnings").toString())
                .contains("backend/src/main/App.java vs backend/**");
    }

    // ── what must stay silent ─────────────────────────────────────────────────

    @Test
    @DisplayName("a clean claim looks exactly as before: no warnings field, no events")
    void cleanClaimIsSilent() throws Exception {
        Long itemA = createItem("Card A", projectA, List.of("docs/**"));
        makeReady(itemA);
        claim(itemA, actorA);

        Long itemB = createItem("Card B", projectA, List.of("frontend/app.js"));
        makeReady(itemB);
        JsonNode claimB = claim(itemB, actorB);

        assertThat(claimB.has("overlapWarnings")).isFalse();
        assertThat(overlapEvents(readInbox(actorA))).isEmpty();
        assertThat(overlapEvents(readInbox(actorB))).isEmpty();
    }

    @Test
    @DisplayName("an item that declared nothing never warns and is never a candidate")
    void undeclaredIsInert() throws Exception {
        Long itemA = createItem("Touching A", projectA, List.of(API_RS));
        makeReady(itemA);
        claim(itemA, actorA);

        Long itemB = createItem("Silent B", projectA, null);
        makeReady(itemB);
        JsonNode claimB = claim(itemB, actorB);

        assertThat(claimB.has("overlapWarnings")).isFalse();
        assertThat(overlapEvents(readInbox(actorA))).isEmpty();
    }

    @Test
    @DisplayName("the same touches in a different project are different codebases — no overlap")
    void overlapIsProjectScoped() throws Exception {
        Long itemA = createItem("A in project A", projectA, List.of(API_RS));
        makeReady(itemA);
        claim(itemA, actorA);

        Long itemB = createItem("B in project B", projectB, List.of(API_RS));
        makeReady(itemB);
        JsonNode claimB = claim(itemB, actorB);

        assertThat(claimB.has("overlapWarnings")).isFalse();
    }

    @Test
    @DisplayName("branch entries overlap only with the identical branch, never with a path")
    void branchNamespaceIsSeparate() throws Exception {
        Long itemA = createItem("Branch A", projectA, List.of("branch:myhsn-29-auth"));
        makeReady(itemA);
        claim(itemA, actorA);

        Long itemB = createItem("Branch B", projectA, List.of("branch:myhsn-29-auth"));
        makeReady(itemB);
        JsonNode claimB = claim(itemB, actorB);
        assertThat(claimB.get("overlapWarnings").toString()).contains("branch:myhsn-29-auth");

        // a path that looks like the branch name is not the branch:
        Long itemC = createItem("Path C", projectA, List.of("myhsn-29-auth"));
        // itemB is still claimed; C's touches rewrite must not collide with the branch entry.
        mockMvc.perform(put("/api/v1/work-items/" + itemC)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"touches\":[\"myhsn-29-auth\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.overlapWarnings").doesNotExist());
    }

    // ── the update door ───────────────────────────────────────────────────────

    @Test
    @DisplayName("rewriting touches on an active item runs the check and notifies the other holder")
    void updateTouchesTriggersCheck() throws Exception {
        Long itemA = createItem("Card A", projectA, List.of(API_RS));
        makeReady(itemA);
        claim(itemA, actorA);

        Long itemB = createItem("Card B", projectA, null);
        makeReady(itemB);
        claim(itemB, actorB);
        assertThat(overlapEvents(readInbox(actorA))).isEmpty();

        authenticate(OWNER, actorB);
        mockMvc.perform(put("/api/v1/work-items/" + itemB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"touches\":[\"" + API_RS + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.overlapWarnings[0]").exists());

        List<JsonNode> eventsA = overlapEvents(readInbox(actorA));
        assertThat(eventsA).hasSize(1);
        assertThat(eventsA.get(0).get("payload").get("with_item_id").asLong()).isEqualTo(itemB);
    }

    @Test
    @DisplayName("clearing touches runs the check too and finds nothing — no warning")
    void clearingTouchesIsSilent() throws Exception {
        Long itemA = createItem("Card A", projectA, List.of(API_RS));
        makeReady(itemA);
        claim(itemA, actorA);

        Long itemB = createItem("Card B", projectA, List.of(API_RS));
        makeReady(itemB);
        claim(itemB, actorB); // this claim warns — expected

        authenticate(OWNER, actorB);
        mockMvc.perform(put("/api/v1/work-items/" + itemB)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"touches\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.overlapWarnings").doesNotExist());
    }

    // ── shape of the declaration ──────────────────────────────────────────────

    @Test
    @DisplayName("touches round-trip through the read DTO")
    void touchesRoundTrip() throws Exception {
        Long item = createItem("Round trip", projectA, List.of(API_RS, "branch:feat/x"));
        authenticate(OWNER, actorA);
        mockMvc.perform(get("/api/v1/work-items/" + item))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.touches[0]").value(API_RS))
                .andExpect(jsonPath("$.touches[1]").value("branch:feat/x"));
    }

    @Test
    @DisplayName("an entry containing a comma is refused — the encoding has no escaping dialect")
    void commaEntryRefused() throws Exception {
        mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + projectA + ",\"title\":\"Comma\","
                                + "\"touches\":[\"a,b\"]}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("an over-long entry is refused before it reaches the column")
    void overLongEntryRefused() throws Exception {
        String entry = "x".repeat(201);
        mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":" + projectA + ",\"title\":\"Long\","
                                + "\"touches\":[\"" + entry + "\"]}"))
                .andExpect(status().isBadRequest());
    }
}
