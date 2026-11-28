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
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemDependencyRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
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
 * WIKI4AI-237 gaps B, C and D: the audit of an edit, the warning a refused retirement
 * leaves behind, and the reason reaching the trail.
 *
 * <p>The card's three sentences under test:
 * <ul>
 *   <li><b>§3</b> — "úpravy všetkých polí s auditom kto/kedy/čo/prečo; agent na bežiacej
 *       položke dostane inbox varovanie". Before this layer a rename wrote nothing at all:
 *       WIKI4AI-145 declared a rename not a state change and the trail stayed silent.</li>
 *   <li><b>§4</b> — "bežiacu položku nemožno umlčať; agent je varovaný". The 409 already
 *       refused the retirement; what was missing is that the refusal was silent, because
 *       the transaction that would have carried any notice was rolled back by the refusal
 *       itself.</li>
 *   <li><b>§3</b> again — the reason a caller sends with an edit or a transition used to
 *       reach only the automatic comment, never the audit row.</li>
 * </ul>
 *
 * <p>Everything here is asserted against a real database (H2, the test profile), through
 * the same REST doors a human and an agent use. No mock of the audit itself: an audit
 * written by a mock proves nothing about whether it survives a rollback.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class WorkItem237AuditIntegrationTest {

    private static final String OWNER = "wi237d-owner";
    private static final String AGENT_HANDLE = "wi237d-agent";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private WorkItemEventRepository workItemEventRepository;
    @Autowired private WorkItemDependencyRepository dependencyRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private ApiTokenRepository apiTokenRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;
    @Autowired private ProjectService projectService;

    private Long projectId;
    private Long agentActorId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        agentActorId = saveActor(AGENT_HANDLE, OWNER).getId();
        projectId = createProject("WI237D Public", Project.VISIBILITY_PUBLIC, OWNER).getId();
        assign(projectId, agentActorId, ProjectActor.ROLE_PLANNER);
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
        jdbcTemplate.execute("DELETE FROM work_item_events");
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
                        .content("{\"status\": \"" + status + "\"}"))
                .andExpect(status().isOk());
    }

    private void putJson(Long itemId, String json) throws Exception {
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk());
    }

    private void claim(Long itemId) throws Exception {
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/claim"))
                .andExpect(status().isOk());
    }

    /** The trail of one item, parsed payloads included. */
    private List<WorkItemEvent> trailOf(Long itemId) {
        return workItemEventRepository.findByWorkItemIdOrderByCreatedAtAscIdAsc(itemId);
    }

    private List<String> namesOf(Long itemId) {
        return trailOf(itemId).stream().map(WorkItemEvent::getEvent).toList();
    }

    private WorkItemEvent onlyEvent(Long itemId, String event) {
        List<WorkItemEvent> matches = trailOf(itemId).stream()
                .filter(candidate -> event.equals(candidate.getEvent()))
                .toList();
        assertThat(matches).as("exactly one '%s' row for item %s", event, itemId).hasSize(1);
        return matches.get(0);
    }

    /** The newest row of one kind — a fixture that moves the item twice has two. */
    private WorkItemEvent lastEvent(Long itemId, String event) {
        List<WorkItemEvent> matches = trailOf(itemId).stream()
                .filter(candidate -> event.equals(candidate.getEvent()))
                .toList();
        assertThat(matches).as("at least one '%s' row for item %s", event, itemId).isNotEmpty();
        return matches.get(matches.size() - 1);
    }

    private Map<String, Object> payloadOf(WorkItemEvent event) throws Exception {
        if (event.getPayload() == null || event.getPayload().isBlank()) {
            return Map.of();
        }
        return objectMapper.readValue(event.getPayload(),
                objectMapper.getTypeFactory().constructMapType(HashMap.class, String.class, Object.class));
    }

    private JsonNode commentsOf(Long itemId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("content");
    }

    private JsonNode readInbox(Long actorId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + actorId + "/inbox"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private List<JsonNode> streamOf(JsonNode inbox, String stream) {
        List<JsonNode> items = new ArrayList<>();
        inbox.get("items").forEach(node -> {
            if (stream.equals(node.get("stream").asText())) {
                items.add(node);
            }
        });
        return items;
    }

    // ── gap B: an edit of a field is audited ──────────────────────────────────

    @Nested
    @DisplayName("gap B — an edit of a field is audited (kto, kedy, čo, prečo)")
    class FieldEditAudit {

        @Test
        @DisplayName("a rename leaves 'fields_changed' with the field, the pair and the reason")
        void renameIsAudited() throws Exception {
            Long id = createItem("before the edit");

            putJson(id, "{\"title\": \"after the edit\", \"reason\": \"retitled for the card\"}");

            WorkItemEvent event = onlyEvent(id, WorkItemEvent.EVENT_FIELDS_CHANGED);
            // kto: the acting actor is the row's actor, as for every other kind.
            assertThat(event.getActorId()).isEqualTo(agentActorId);
            // kedy: the row carries its own timestamp.
            assertThat(event.getCreatedAt()).isNotNull();
            // No status pair: an edit is not a transition, and the trail must not pretend.
            assertThat(event.getFromStatus()).isNull();
            assertThat(event.getToStatus()).isNull();

            Map<String, Object> payload = payloadOf(event);
            assertThat(payload.get("fields")).isEqualTo(List.of("title"));
            assertThat((Map<String, Object>) payload.get("changes")).containsEntry("title",
                    Map.of("from", "before the edit", "to", "after the edit"));
            assertThat(payload.get("reason")).isEqualTo("retitled for the card");
            assertThat(payload.get("status")).isEqualTo("backlog");
        }

        @Test
        @DisplayName("a field sent back unchanged changes nothing and records nothing")
        void unchangedValueRecordsNothing() throws Exception {
            Long id = createItem("steady");

            putJson(id, "{\"title\": \"steady\", \"priority\": \"medium\", \"reason\": \"no-op\"}");

            assertThat(namesOf(id)).as("the audit answers what became different, not what was sent")
                    .containsExactly(WorkItemEvent.EVENT_CREATED);
        }

        @Test
        @DisplayName("text fields are named, not copied into the trail")
        void textFieldsAreNamedNotCopied() throws Exception {
            Long id = createItem("body test");

            putJson(id, "{\"title\": \"retitled\", \"body\": \"a long body\","
                    + " \"labels\": [\"kind:bug\"], \"reason\": \"triaged\"}");

            Map<String, Object> payload = payloadOf(onlyEvent(id, WorkItemEvent.EVENT_FIELDS_CHANGED));
            assertThat((List<String>) payload.get("fields")).contains("title", "body", "labels");
            Map<String, Object> changes = (Map<String, Object>) payload.get("changes");
            assertThat(changes).as("the bounded scalar gets a pair")
                    .containsKey("title");
            assertThat(changes).as("body and labels are recorded by name; their values stay in the item")
                    .doesNotContainKeys("body", "labels");
        }

        @Test
        @DisplayName("the thread carries the edit as a note naming the fields and the reason")
        void theThreadCarriesTheEdit() throws Exception {
            Long id = createItem("threaded");

            putJson(id, "{\"title\": \"renamed\", \"priority\": \"high\", \"reason\": \"needed now\"}");

            JsonNode comments = commentsOf(id);
            List<String> bodies = new ArrayList<>();
            comments.forEach(node -> bodies.add(node.get("body").asText()));
            assertThat(bodies).anySatisfy(body -> assertThat(body)
                    .contains("Fields changed: title, priority")
                    .contains("`" + AGENT_HANDLE + "`")
                    .contains("Reason: needed now"));
        }

        @Test
        @DisplayName("the agent holding the item reads the edit in its inbox")
        void theHolderReadsIt() throws Exception {
            Long id = createItem("in flight");
            setStatus(id, "ready");
            claim(id);

            putJson(id, "{\"title\": \"renamed under the agent\", \"reason\": \"scope clarified\"}");

            List<JsonNode> comments = streamOf(readInbox(agentActorId), "comment");
            assertThat(comments).as("the inbox comment stream is 'comments of items I hold'")
                    .anySatisfy(node -> assertThat(node.get("body").asText())
                            .contains("Fields changed: title")
                            .contains("Reason: scope clarified"));
        }

        @Test
        @DisplayName("an edit that also moves the state leaves both records, each with its own shape")
        void editAndTransitionAreSeparateRecords() throws Exception {
            Long id = createItem("moving and renaming");

            putJson(id, "{\"title\": \"renamed\", \"status\": \"ready\", \"reason\": \"groomed\"}");

            assertThat(namesOf(id)).containsExactly(
                    WorkItemEvent.EVENT_CREATED,
                    WorkItemEvent.EVENT_STATUS_CHANGED,
                    WorkItemEvent.EVENT_FIELDS_CHANGED);
            WorkItemEvent status = onlyEvent(id, WorkItemEvent.EVENT_STATUS_CHANGED);
            assertThat(status.getFromStatus()).isEqualTo("backlog");
            assertThat(status.getToStatus()).isEqualTo("ready");
            WorkItemEvent edit = onlyEvent(id, WorkItemEvent.EVENT_FIELDS_CHANGED);
            assertThat(edit.getFromStatus()).isNull();
            assertThat(edit.getToStatus()).isNull();
        }
    }

    // ── gap D: the reason reaches the trail ───────────────────────────────────

    @Nested
    @DisplayName("gap D — the reason reaches the audit row, not only the comment")
    class ReasonInTrail {

        @Test
        @DisplayName("a transition with a reason carries it in the event payload")
        void transitionCarriesReason() throws Exception {
            Long id = createItem("to promote");

            putJson(id, "{\"status\": \"ready\", \"reason\": \"dependencies met\"}");

            WorkItemEvent event = onlyEvent(id, WorkItemEvent.EVENT_STATUS_CHANGED);
            assertThat(payloadOf(event)).containsEntry("reason", "dependencies met");
        }

        @Test
        @DisplayName("a transition without a reason keeps the row exactly as it was: no payload")
        void transitionWithoutReasonKeepsRowIdentical() throws Exception {
            Long id = createItem("to promote silently");

            putJson(id, "{\"status\": \"ready\"}");

            WorkItemEvent event = onlyEvent(id, WorkItemEvent.EVENT_STATUS_CHANGED);
            assertThat(event.getPayload()).as("no reason sent, no key invented")
                    .isIn(null, "");
        }

        @Test
        @DisplayName("a release leaves the reason on both rows of the transition")
        void releaseCarriesReasonOnBothRows() throws Exception {
            Long id = createItem("to release");
            setStatus(id, "ready");
            claim(id);

            putJson(id, "{\"status\": \"ready\", \"reason\": \"blocked on 231\"}");

            Map<String, Object> changed = payloadOf(lastEvent(id, WorkItemEvent.EVENT_STATUS_CHANGED));
            Map<String, Object> released = payloadOf(onlyEvent(id, WorkItemEvent.EVENT_CLAIM_RELEASED));
            assertThat(changed).containsEntry("reason", "blocked on 231");
            assertThat(released).containsEntry("reason", "blocked on 231");
        }

        @Test
        @DisplayName("a retirement carries its mandatory reason into the trail")
        void retirementCarriesReason() throws Exception {
            Long id = createItem("to retire");

            mockMvc.perform(post("/api/v1/work-items/" + id + "/cancel")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\": \"superseded by 231\"}"))
                    .andExpect(status().isOk());

            WorkItemEvent event = onlyEvent(id, WorkItemEvent.EVENT_STATUS_CHANGED);
            assertThat(event.getToStatus()).isEqualTo("cancelled");
            assertThat(payloadOf(event)).containsEntry("reason", "superseded by 231");
        }
    }

    // ── gap C: a refused retirement warns the holder ──────────────────────────

    @Nested
    @DisplayName("gap C — a refused retirement is not silent for the agent holding the item")
    class CancelWarning {

        @Test
        @DisplayName("the 409 leaves 'cancel_requested' addressed at the holder, and changes nothing")
        void heldCancelWarnsHolder() throws Exception {
            Long id = createItem("in flight");
            setStatus(id, "ready");
            claim(id);

            mockMvc.perform(post("/api/v1/work-items/" + id + "/cancel")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\": \"we are stopping this\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("CANCEL_REQUIRES_RELEASE")))
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("notified")));

            // The refusal really refused: the item is untouched and still held.
            assertThat(workItemRepository.findById(id)).get().satisfies(item -> {
                assertThat(item.getStatus()).isEqualTo("claimed");
                assertThat(item.getAssigneeActorId()).isEqualTo(agentActorId);
            });

            // And the warning survived the rollback of the request that produced it.
            WorkItemEvent warning = onlyEvent(id, WorkItemEvent.EVENT_CANCEL_REQUESTED);
            assertThat(warning.getActorId()).as("addressed at the holder, like 'overlap'")
                    .isEqualTo(agentActorId);
            assertThat(warning.getFromStatus()).isNull();
            assertThat(warning.getToStatus()).isNull();
            Map<String, Object> payload = payloadOf(warning);
            assertThat(payload).containsEntry("cancel_reason", "we are stopping this")
                    .containsEntry("item_status", "claimed");
            // The id comes back from JSON as an Integer; compare it as a number.
            assertThat(((Number) payload.get("requested_by_actor_id")).longValue())
                    .isEqualTo(agentActorId);
        }

        @Test
        @DisplayName("the holder reads the attempt in its inbox events stream")
        void holderReadsTheAttempt() throws Exception {
            Long id = createItem("mine until someone else decides");
            setStatus(id, "ready");
            claim(id);

            mockMvc.perform(post("/api/v1/work-items/" + id + "/cancel")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\": \"try to silence me\"}"))
                    .andExpect(status().isConflict());

            List<JsonNode> events = streamOf(readInbox(agentActorId), "events");
            assertThat(events).anySatisfy(node -> {
                // An event-stream item carries its kind, like every other event of this
                // stream ('overlap', 'ci_finished'): the inbox names the fact, not a field
                // called 'event'.
                assertThat(node.get("kind").asText()).isEqualTo("cancel_requested");
                assertThat(node.get("title").asText()).isEqualTo("mine until someone else decides");
                assertThat(node.get("payload").get("cancel_reason").asText())
                        .isEqualTo("try to silence me");
            });
        }

        @Test
        @DisplayName("a cascade refused on a held dependent warns that dependent's holder")
        void heldDependentWarnsItsHolder() throws Exception {
            Long blocker = createItem("blocker");
            Long dependent = createItem("dependent");
            // The dependent is put to work first and only then learns it depends on
            // something unfinished — the shape the cascade meets in practice, and the
            // only one where a dependent can be held while its blocker is still
            // cancellable (a dependency is met when the blocker is done or cancelled,
            // and neither of those can be retired by a cascade).
            setStatus(dependent, "ready");
            claim(dependent);
            mockMvc.perform(post("/api/v1/work-items/" + dependent + "/dependencies")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"dependsOn\": [" + blocker + "]}"))
                    .andExpect(status().isOk());

            mockMvc.perform(post("/api/v1/work-items/" + blocker + "/cancel")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\": \"retire the pair\", \"dependents\": \"cancel\"}"))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("dependent work item " + dependent)));

            WorkItemEvent warning = onlyEvent(dependent, WorkItemEvent.EVENT_CANCEL_REQUESTED);
            assertThat(warning.getActorId()).isEqualTo(agentActorId);
            assertThat(trailOf(blocker)).as("the blocker was not retired either")
                    .extracting(WorkItemEvent::getEvent)
                    .doesNotContain(WorkItemEvent.EVENT_CANCEL_REQUESTED);
            assertThat(workItemRepository.findById(blocker).orElseThrow().getStatus())
                    .isEqualTo("backlog");
            assertThat(dependencyRepository.findByDependsOnItemId(blocker)).as("no edge was dropped")
                    .hasSize(1);
        }

        @Test
        @DisplayName("an unheld retirement succeeds and warns nobody")
        void unheldCancelWarnsNobody() throws Exception {
            Long id = createItem("nobody is on it");

            mockMvc.perform(post("/api/v1/work-items/" + id + "/cancel")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\": \"not needed\"}"))
                    .andExpect(status().isOk());

            assertThat(namesOf(id)).as("a retirement that happened needs no warning about an attempt")
                    .doesNotContain(WorkItemEvent.EVENT_CANCEL_REQUESTED);
        }
    }
}
