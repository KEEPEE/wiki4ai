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
import org.junit.jupiter.api.Nested;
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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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
 * WIKI4AI-213: an {@code @handle} in a comment must reach the named actor's inbox even
 * when the item is not theirs.
 *
 * <h2>The incident this class pins</h2>
 * Two managers, one project. One writes {@code @dsh219-3082-manager} into a comment on an
 * item he claimed. The other agent polls its inbox and sees nothing, so the first one
 * assumes the message was lost and re-types it into an item the other one owns. That
 * workaround — visible in the ticket as duplicated comments — is what an undelivered
 * mention looks like from the outside: a channel that reports success and delivers
 * nothing.
 *
 * <h2>What the streams were before</h2>
 * The inbox had one mention-shaped stream: {@code handoff} comments whose payload names
 * {@code to_handle}, selected only from items the actor owns or created. That is a
 * deliberate WIKI4AI-148/149 design and this class does not touch it — the handoff tests
 * below assert it still behaves exactly as before. What was missing is the text mention,
 * and the row that makes it deliverable is {@code work_item_comment_mentions} (V35).
 *
 * <h2>Rule 5b</h2>
 * {@link #cleanState()} runs before and after every test. {@code work_item_comment_mentions}
 * is cleared first: in production the FK of V35 cascades with the comment, but the test
 * schema is generated from the entities, which reference ids rather than associations, so
 * nothing cascades here and an explicit delete is the honest fixture.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-213: @mention delivery into the inbox of the actor that was named")
class WorkItemMentionIntegrationTest {

    private static final String OWNER = "w213_owner";
    private static final String OTHER = "w213_other";

    private static final String AUTHOR_HANDLE = "w213-author";
    private static final String TARGET_HANDLE = "w213-target";
    private static final String OUTSIDER_HANDLE = "w213-outsider";
    private static final String VIEWER_HANDLE = "w213-viewer";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private WorkItemCommentRepository workItemCommentRepository;

    @Autowired
    private WorkItemEventRepository workItemEventRepository;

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

    private Long authorActorId;
    private Long targetActorId;
    private Long outsiderActorId;
    private Long viewerActorId;
    private Long projectId;

    // ── Fixtures ──────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(OTHER, Role.USER);

        authorActorId = saveActor(AUTHOR_HANDLE, OWNER).getId();
        targetActorId = saveActor(TARGET_HANDLE, OTHER).getId();
        outsiderActorId = saveActor(OUTSIDER_HANDLE, OTHER).getId();
        viewerActorId = saveActor(VIEWER_HANDLE, OTHER).getId();

        projectId = projectService.createProject(
                ProjectCreateDTO.builder()
                        .name("WI213 Public")
                        .visibility(Project.VISIBILITY_PUBLIC)
                        .build(),
                OWNER).getId();

        // Author, target and a viewer are members; the outsider is deliberately not.
        addProjectActor(projectId, authorActorId, ProjectActor.ROLE_WORKER);
        addProjectActor(projectId, targetActorId, ProjectActor.ROLE_WORKER);
        addProjectActor(projectId, viewerActorId, ProjectActor.ROLE_VIEWER);

        authenticate(OWNER, authorActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** mentions → comments → events → items → project_actors → permissions → tokens → actors → projects → users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comment_mentions");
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
        actor.setStatus(Actor.STATUS_ACTIVE);
        actor.setOwnerUserId(userIdOf(ownerUsername));
        return actorRepository.save(actor);
    }

    private void addProjectActor(Long projectId, Long actorId, String role) {
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId)
                .actorId(actorId)
                .role(role)
                .build());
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

    /** An item the AUTHOR created and claimed — so it is not in the target's scope. */
    private Long createItemClaimedByAuthor(String title) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", projectId);
        body.put("title", title);
        MvcResult created = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        Long id = objectMapper.readTree(created.getResponse().getContentAsString()).get("id").asLong();

        Map<String, Object> status = new HashMap<>();
        status.put("status", "ready");
        mockMvc.perform(put("/api/v1/work-items/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(status)))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/work-items/" + id + "/claim"))
                .andExpect(status().isOk());
        return id;
    }

    /** An item the TARGET created, so the handoff stream of WIKI4AI-148 covers it. */
    private Long createItemCreatedByTarget(String title) throws Exception {
        authenticate(OTHER, targetActorId);
        Long id = createItemClaimedByAuthor(title);
        authenticate(OWNER, authorActorId);
        return id;
    }

    private JsonNode postComment(Long itemId, String kind, String text, Map<String, Object> payload)
            throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("body", text);
        if (payload != null) {
            body.put("payload", payload);
        }
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode readInbox(Long actorId, String username, String cursor) throws Exception {
        authenticate(username, actorId);
        String query = (cursor == null) ? "" : "?cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8);
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + actorId + "/inbox" + query))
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

    private long mentionRows() {
        Long count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM work_item_comment_mentions", Long.class);
        return (count == null) ? 0L : count;
    }

    // ── The reported bug ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("the mention reaches an actor who does not own the item")
    class Delivery {

        @Test
        @DisplayName("comment on somebody else's item names an actor → that actor's inbox carries it")
        void mentionOnForeignItemReachesTheNamedActorInbox() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 foreign item");

            // The author claims the item and then names the other agent in a plain note.
            // Nothing about this comment is a handoff: kind is 'note', payload is absent.
            postComment(itemId, "note",
                    "@" + TARGET_HANDLE + " pozri toto rozhodnutie, potrebujem review.", null);

            assertThat(mentionRows()).isEqualTo(1L);

            JsonNode inbox = readInbox(targetActorId, OTHER, null);
            List<JsonNode> mentions = streamOf(inbox, "mention");
            assertThat(mentions).as("the named actor must be told, item or no item")
                    .hasSize(1);
            assertThat(mentions.get(0).get("body").asText()).contains("potrebujem review");
            assertThat(mentions.get(0).get("stream").asText()).isEqualTo("mention");
            // The page names the item, so the actor can act on it without a second read.
            assertThat(mentions.get(0).get("title").asText()).isEqualTo("WI213 foreign item");

            // And the author's own 'comment' stream is unchanged: the mention is a delivery
            // to the named actor, not a second copy for the person who wrote it.
            JsonNode authorInbox = readInbox(authorActorId, OWNER, null);
            assertThat(streamOf(authorInbox, "mention"))
                    .as("a comment is not a mention of its own author")
                    .isEmpty();
        }

        @Test
        @DisplayName("a viewer is delivered to: reading is enough to be told")
        void viewerIsDeliveredTo() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 viewer mention");
            postComment(itemId, "note", "@" + VIEWER_HANDLE + " zajíma tě to?", null);

            assertThat(mentionRows()).isEqualTo(1L);
            assertThat(streamOf(readInbox(viewerActorId, OTHER, null), "mention")).hasSize(1);
        }

        @Test
        @DisplayName("the cursor does not offer the same mention twice")
        void cursorDoesNotRepeatAMention() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 cursor");
            postComment(itemId, "note", "@" + TARGET_HANDLE + " jednorázově.", null);

            JsonNode first = readInbox(targetActorId, OTHER, null);
            assertThat(streamOf(first, "mention")).hasSize(1);

            JsonNode second = readInbox(targetActorId, OTHER, first.get("nextCursor").asText());
            assertThat(streamOf(second, "mention"))
                    .as("a mention already read must not be re-offered")
                    .isEmpty();
        }
    }

    // ── The handoff stream of WIKI4AI-148/149 stays as it was ─────────────────

    @Nested
    @DisplayName("handoff semantics unchanged, and no double delivery")
    class Handoff {

        @Test
        @DisplayName("a handoff on an item outside my scope still arrives (WIKI4AI-148)")
        void handoffStillDelivers() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 handoff only");

            postComment(itemId, "handoff", "předávám, potřebuji odpověď.",
                    Map.of("to_handle", TARGET_HANDLE, "context", "reason"));

            assertThat(streamOf(readInbox(targetActorId, OTHER, null), "mention")).hasSize(1);
        }

        @Test
        @DisplayName("a handoff that also writes @handle is ONE inbox item, not two")
        void handoffAndMentionAreOneItem() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 handoff plus mention");

            postComment(itemId, "handoff",
                    "@" + TARGET_HANDLE + " předávám tuto úlohu.",
                    Map.of("to_handle", TARGET_HANDLE, "context", "reason"));

            List<JsonNode> mentions = streamOf(readInbox(targetActorId, OTHER, null), "mention");
            assertThat(mentions)
                    .as("the same fact must not arrive twice in one page")
                    .hasSize(1);
        }

        @Test
        @DisplayName("a handoff addressed to a third actor is not delivered to me")
        void handoffToSomeoneElseIsNotMine() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 handoff elsewhere");

            postComment(itemId, "handoff", "předávám divákovi.",
                    Map.of("to_handle", VIEWER_HANDLE, "context", "reason"));

            assertThat(streamOf(readInbox(targetActorId, OTHER, null), "mention")).isEmpty();
            assertThat(streamOf(readInbox(viewerActorId, OTHER, null), "mention")).hasSize(1);
        }

        @Test
        @DisplayName("an item I own delivers once, through the comment stream")
        void ownItemIsNotDeliveredTwice() throws Exception {
            // The mention stream of WIKI4AI-148 deliberately excludes items the actor owns —
            // those comments already arrive through the 'comment' stream. A mention row for
            // such an actor would show the identical comment twice in one page, under two
            // stream names, which is noise that trains an agent to skim the inbox.
            Long itemId = createItemCreatedByTarget("WI213 my own item");

            postComment(itemId, "note", "@" + TARGET_HANDLE + " připomínám na tvé úloze.", null);

            assertThat(mentionRows())
                    .as("no row: the comment stream already carries this comment to him")
                    .isZero();

            JsonNode inbox = readInbox(targetActorId, OTHER, null);
            assertThat(streamOf(inbox, "mention")).isEmpty();
            // WIKI4AI-216 writes an automatic 'status' comment for every state change, so this
            // stream legitimately carries more than one row for one item. What must never
            // happen is the SAME comment arriving twice under two stream names — so count the
            // mention itself, not every row in the stream.
            assertThat(streamOf(inbox, "comment"))
                    .filteredOn(row -> "note".equals(row.path("kind").asText("")))
                    .as("the mention reaches him once, through the comment stream")
                    .hasSize(1);
        }
    }

    // ── What is not a mention ─────────────────────────────────────────────────

    @Nested
    @DisplayName("unknown handles warn, prose does not")
    class Noise {

        @Test
        @DisplayName("handle-shaped but unknown → 201 with a warning and no row")
        void unknownHandleWarns() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 typo");

            JsonNode created = postComment(itemId, "note",
                    "@" + TARGET_HANDLE + " a také @w213-typo-manAGER, prosím.", null);

            // The lowercase-shape rule means '@w213-typo-manAGER' is not handle-shaped
            // (uppercase), so only the correctly-shaped unknown token is reported.
            assertThat(created.has("warnings")).isTrue();
            List<String> warnings = new ArrayList<>();
            created.get("warnings").forEach(node -> warnings.add(node.asText()));
            assertThat(warnings).anyMatch(w -> w.contains("not a known actor handle"));
            assertThat(mentionRows()).as("the real handle still wrote its row").isEqualTo(1L);
        }

        @Test
        @DisplayName("a typo'd handle is reported, because that is the failure that looks like success")
        void typoIsNeverSilent() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 typo only");

            JsonNode created = postComment(itemId, "note", "@" + TARGET_HANDLE + "er prosím.", null);

            assertThat(created.has("warnings")).isTrue();
            List<String> warnings = new ArrayList<>();
            created.get("warnings").forEach(node -> warnings.add(node.asText()));
            assertThat(warnings).anyMatch(w -> w.contains(TARGET_HANDLE + "er"));
            assertThat(mentionRows()).isZero();
        }

        @Test
        @DisplayName("code and e-mail at-signs stay silent and write nothing")
        void proseAtSignsAreSilent() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 prose");

            JsonNode created = postComment(itemId, "note",
                    "@param value, @Override, user@example.com, echo @echo — and see "
                            + "https://example.com/@someone-else", null);

            assertThat(created.has("warnings"))
                    .as("prose is not a mention, and a warning about prose is noise")
                    .isFalse();
            assertThat(mentionRows()).isZero();
        }

        @Test
        @DisplayName("a self-mention writes nothing")
        void selfMentionIsNotDelivery() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 self");
            postComment(itemId, "note", "@" + AUTHOR_HANDLE + " odkazuji na sebe.", null);
            assertThat(mentionRows()).isZero();
        }
    }

    // ── The project boundary ──────────────────────────────────────────────────

    @Nested
    @DisplayName("a mention is not a read grant")
    class Boundary {

        @Test
        @DisplayName("an actor outside the project is not delivered to, and the author is told")
        void outsiderIsNotDelivered() throws Exception {
            Long itemId = createItemClaimedByAuthor("WI213 outsider");

            JsonNode created = postComment(itemId, "note", "@" + OUTSIDER_HANDLE + " pomoz.", null);

            assertThat(mentionRows())
                    .as("a mention must not move content across a project boundary")
                    .isZero();
            List<String> warnings = new ArrayList<>();
            created.get("warnings").forEach(node -> warnings.add(node.asText()));
            assertThat(warnings).anyMatch(w -> w.contains("not a member of this project"));

            assertThat(streamOf(readInbox(outsiderActorId, OTHER, null), "mention")).isEmpty();
        }
    }
}
