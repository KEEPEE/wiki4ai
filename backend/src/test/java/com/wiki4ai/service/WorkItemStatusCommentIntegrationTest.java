package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
import com.wiki4ai.repository.WorkItemRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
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
 * WIKI4AI-216: a state change carries its actor and its reason into the thread.
 *
 * <h2>What the card is really about</h2>
 * The incident in the card is not a missing event row. On 2026-11-18 an item went
 * {@code backlog → ready} through a legacy JWT with no {@code actorId}; the trail recorded
 * that transition correctly, and two managers still lost an afternoon to it, because the
 * trail answers "when" and "into what" and the question anybody actually asks is "who, and
 * why". These tests therefore assert the thread, not the trail — the trail is already
 * covered by {@code WorkItemEventIntegrationTest}, which this class deliberately leaves
 * alone.
 *
 * <h2>The four things asserted here</h2>
 * <ol>
 *   <li>a transition writes exactly one {@code status} comment, naming the actor by its
 *       handle and the reason as sent;</li>
 *   <li>what is <em>not</em> a transition writes nothing — a rename, a request that repeats
 *       the current state, and a transition the rules refused;</li>
 *   <li>a caller with no actor is recorded as a named user and says so, which is the case
 *       the card was written from;</li>
 *   <li>the comment reaches the inbox of an actor tied to the item who did not make the
 *       change — the acceptance criterion of the card, and the only part of it that can be
 *       asserted without a human reading a screen.</li>
 * </ol>
 *
 * <h2>Rule 5b</h2>
 * Shared cached H2: {@link #cleanState()} runs before and after every test, children
 * before parents. {@code work_item_comments} is cleared with a native statement because
 * {@code WorkItemCommentRepository.deleteAll()} does not exist (WIKI4AI-148 makes the
 * thread immutable through the API); the same reasoning as in
 * {@code WorkItemEventIntegrationTest}.
 *
 * <h2>Security</h2>
 * {@code addFilters = false}: the credential under test is the one this class installs, in
 * the shape {@code JwtAuthenticationFilter} produces for a {@code w4a_} token. Passing
 * {@code null} as the actor id is the legacy-JWT case — a real account, a real token, no
 * actor behind it — and no request here names an actor in a body (SPEC rule 10).
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-216: a state change writes an attributable status comment")
class WorkItemStatusCommentIntegrationTest {

    private static final String OWNER = "wsc_owner";
    private static final String OTHER = "wsc_other";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private WorkItemEventRepository workItemEventRepository;

    @Autowired
    private WorkItemCommentRepository workItemCommentRepository;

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
    private JdbcTemplate jdbcTemplate;

    private Long ownerActorId;
    private Long otherActorId;
    private Long projectId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(OTHER, Role.USER);

        ownerActorId = saveActor("wsc-agent", OWNER).getId();
        otherActorId = saveActor("wsc-other-agent", OTHER).getId();

        projectId = projectService.createProject(
                ProjectCreateDTO.builder().name("WSC Public").visibility(Project.VISIBILITY_PUBLIC).build(),
                OWNER).getId();

        // OTHER may write in OWNER's project, so its actor can create the item that OWNER
        // will later move. The point of the fixture is a change made by one actor and owed
        // to another. The grant is a project role, not a project_permission row: writing a
        // work item asks for ROLE_WORKER on the actor (WIKI4AI-228), and a legacy
        // permission row does not open that door.
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId)
                .actorId(otherActorId)
                .role(ProjectActor.ROLE_WORKER)
                .build());

        authenticate(OWNER, ownerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, OTHER)) {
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
        return objectMapper.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).get("id").asLong();
    }

    /** PUT with an optional reason. Returns the response body for assertions. */
    private String putStatus(Long id, String status, String reason) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("status", status);
        if (reason != null) {
            body.put("reason", reason);
        }
        MvcResult result = mockMvc.perform(put("/api/v1/work-items/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andReturn();
        return result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The {@code status} comments of an item, oldest first, as stored. */
    private List<JsonNode> statusComments(Long itemId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode page = objectMapper.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        List<JsonNode> out = new java.util.ArrayList<>();
        for (JsonNode comment : page.get("content")) {
            if (WorkItemCommentContract.KIND_STATUS.equals(comment.get("kind").asText())) {
                out.add(comment);
            }
        }
        return out;
    }

    private int commentCount(Long itemId) throws Exception {
        return statusComments(itemId).size();
    }

    private List<JsonNode> inboxCommentItems(Long actorId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + actorId + "/inbox"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).get("items");
        List<JsonNode> out = new java.util.ArrayList<>();
        items.forEach(item -> {
            if ("comment".equals(item.get("stream").asText())) {
                out.add(item);
            }
        });
        return out;
    }

    // ── 1. the transition writes the sentence ─────────────────────────────────

    @Test
    @DisplayName("zmena stavu napíše jeden status komentár s aktérom a dôvodom")
    void transitionWritesOneStatusCommentNamingActorAndReason() throws Exception {
        Long itemId = createItem("WSC item");

        putStatus(itemId, WorkItem.STATUS_READY, "presunuté do fronty M3 podľa D-107");

        List<JsonNode> comments = statusComments(itemId);
        assertThat(comments).as("one transition, one thread entry").hasSize(1);
        JsonNode comment = comments.get(0);
        String body = comment.get("body").asText();
        assertThat(body)
                .contains("backlog")
                .contains(WorkItem.STATUS_READY)
                .contains("`wsc-agent`")
                .contains("presunuté do fronty M3 podľa D-107");
        assertThat(comment.get("payload").get("from_status").asText()).isEqualTo("backlog");
        assertThat(comment.get("payload").get("to_status").asText()).isEqualTo(WorkItem.STATUS_READY);
        assertThat(comment.get("payload").get("changed_by_handle").asText()).isEqualTo("wsc-agent");

        // The trail is untouched: the comment is added beside the event, it does not
        // replace it and it does not stop it from being written.
        assertThat(workItemEventRepository.findByWorkItemIdOrderByCreatedAtAscIdAsc(itemId))
                .anyMatch(event -> WorkItemEvent.EVENT_STATUS_CHANGED.equals(event.getEvent())
                        && ownerActorId.equals(event.getActorId()));
    }

    @Test
    @DisplayName("absentný dôvod sa zapíše ako bez dôvodu, nie ako vymyslená veta")
    void absentReasonIsRecordedAsNoReason() throws Exception {
        Long itemId = createItem("WSC item");

        putStatus(itemId, WorkItem.STATUS_READY, null);

        List<JsonNode> comments = statusComments(itemId);
        assertThat(comments).hasSize(1);
        String body = comments.get(0).get("body").asText();
        assertThat(body).contains(WorkItemStatusCommentService.NO_REASON_TEXT);
        assertThat(body)
                .as("the API does not invent a reason nobody gave")
                .doesNotContain("as requested")
                .doesNotContain("no reason given by the system");
    }

    // ── 2. what is not a transition writes nothing ────────────────────────────

    @Test
    @DisplayName("pomenovanie bez zmeny stavu nenapíše komentár")
    void renameOnlyWritesNoComment() throws Exception {
        Long itemId = createItem("WSC item");

        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"WSC item, premenované\",\"reason\":\"len titulok\"}"))
                .andExpect(status().isOk());

        assertThat(commentCount(itemId)).isZero();
    }

    @Test
    @DisplayName("zopakovanie súčasného stavu nenapíše komentár")
    void sameStatusWritesNoComment() throws Exception {
        Long itemId = createItem("WSC item");

        putStatus(itemId, WorkItem.STATUS_BACKLOG, "nikam sa neposúva");

        assertThat(commentCount(itemId)).isZero();
    }

    @Test
    @DisplayName("zamietnutý prechod nenechá vo vlákne stopu")
    void refusedTransitionLeavesNoComment() throws Exception {
        Long itemId = createItem("WSC item");

        // backlog -> done is not a legal transition.
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"done\",\"reason\":\"skúsime to\"}"))
                .andExpect(status().isConflict());

        assertThat(commentCount(itemId)).isZero();
        assertThat(workItemRepository.findById(itemId).orElseThrow().getStatus())
                .isEqualTo(WorkItem.STATUS_BACKLOG);
    }

    // ── 3. the caller with no actor ───────────────────────────────────────────

    @Test
    @DisplayName("legacy JWT bez aktora zapíše používateľa a povie, že aktor nebol")
    void callerWithoutActorIsNamedAndSaysSo() throws Exception {
        Long itemId = createItem("WSC item");

        authenticate(OWNER, null);
        putStatus(itemId, WorkItem.STATUS_READY, "posunuté človekom cez legacy token");

        List<JsonNode> comments = statusComments(itemId);
        assertThat(comments).hasSize(1);
        JsonNode comment = comments.get(0);
        assertThat(comment.get("body").asText())
                .contains(OWNER)
                .contains("(bez actora)");
        // The DTO omits a null author, so the assertion goes to the stored row: the point
        // is that no actor is claimed for a write that had none.
        assertThat(workItemCommentRepository.findById(comment.get("id").asLong())
                .orElseThrow().getAuthorActorId())
                .as("no actor is claimed for a write that had none")
                .isNull();
        assertThat(comment.get("payload").get("changed_by_username").asText()).isEqualTo(OWNER);
    }

    // ── 4. the acceptance criterion: the inbox of the actors of the item ──────

    @Test
    @DisplayName("komentár zmeny stavu vidí v inboxe aj aktér, ktorý zmenu nespravil")
    void actorTiedToItemReadsTheCommentInTheInbox() throws Exception {
        // OTHER's actor creates the item; OWNER's actor moves it. The inbox is read as the
        // user behind each actor, because an inbox belongs to its actor and the API says so.
        authenticate(OTHER, otherActorId);
        Long itemId = createItem("WSC item created by OTHER's actor in OWNER's project");

        authenticate(OWNER, ownerActorId);
        putStatus(itemId, WorkItem.STATUS_READY, "beriem do fronty");

        authenticate(OTHER, otherActorId);
        List<JsonNode> otherInbox = inboxCommentItems(otherActorId);
        assertThat(otherInbox)
                .as("the actor tied to the item, who did not make the change, is owed the sentence")
                .anyMatch(item -> item.get("workItemId").asLong() == itemId
                        && "status".equals(item.get("kind").asText()));

        // The boundary of delivery, stated rather than glossed over: the comment stream is
        // scoped to items the actor created or holds, so the actor that MADE the change
        // reads it only when it is also tied to the item. OWNER owns the project but is not
        // tied to this item, and is not sent a copy of a sentence it wrote itself.
        authenticate(OWNER, ownerActorId);
        List<JsonNode> ownerInbox = inboxCommentItems(ownerActorId);
        assertThat(ownerInbox)
                .as("an actor that is not tied to the item is not owed its thread")
                .noneMatch(item -> item.get("workItemId").asLong() == itemId);

        authenticate(OTHER, otherActorId);
        long rowsForItem = inboxCommentItems(otherActorId).stream()
                .filter(item -> item.get("workItemId").asLong() == itemId)
                .count();
        assertThat(rowsForItem)
                .as("one transition, one inbox row — the status comment is not duplicated"
                        + " into another stream of the same inbox")
                .isEqualTo(1L);
    }

    // ── 5. the guard of WIKI4AI-234 applies to the automatic comment ──────────

    @Test
    @DisplayName("dôvod s formátom tajomstva sa zamietne a stav sa neposunie")
    void reasonWithASecretFormatIsRefusedAndTheMoveRollsBack() throws Exception {
        Long itemId = createItem("WSC item");

        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ready\","
                                + "\"reason\":\"klúč glpat-ABCDEFGHIJKLMNOP1234 patrí do vaultu\"}"))
                .andExpect(status().isUnprocessableEntity());

        assertThat(workItemRepository.findById(itemId).orElseThrow().getStatus())
                .as("a change whose own explanation was refused does not happen")
                .isEqualTo(WorkItem.STATUS_BACKLOG);
        assertThat(commentCount(itemId)).isZero();
    }

    // ── 6. the reason is not a field of the item ──────────────────────────────

    @Test
    @DisplayName("dôvod nie je pole položky, item ho nevracia")
    void reasonIsNotStoredOnTheItem() throws Exception {
        Long itemId = createItem("WSC item");

        String updated = putStatus(itemId, WorkItem.STATUS_READY, "dôvod, ktorý nikam nepatrí");
        JsonNode item = objectMapper.readTree(updated);

        assertThat(item.has("reason"))
                .as("the reason belongs to the thread, not to the item")
                .isFalse();
        assertThat(statusComments(itemId).get(0).get("body").asText()).contains("nikam nepatrí");
    }
}
