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

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for WIKI4AI-243: correcting a comment by superseding it, and the
 * advisory substitution warnings — against the real H2 database, the real
 * {@link WorkItemCommentService}, the real {@link com.wiki4ai.controller.WorkItemCommentController}
 * and the real {@link RequestActorResolver}.
 *
 * <h2>The design these tests pin down</h2>
 * A comment is immutable (WIKI4AI-148: four enforcement layers, asserted in
 * {@code WorkItemCommentIntegrationTest.ImmutableIsEnforced}). The correction of a
 * comment is therefore <b>another comment</b> carrying the payload key
 * {@code supersedes_comment_id}; the replaced comment gains the added read field
 * {@code supersededBy}. Nothing updates or deletes a comment row here, and these tests
 * would fail the moment somebody added a real UPDATE path: the entity's
 * {@code @PreUpdate} and the repository's refusals still stand.
 *
 * <h2>The backward-compatibility proofs (D-85, the card's own gate)</h2>
 * <ul>
 *   <li>{@link BackwardCompatibility#plainPostResponseIsUnchanged} — a POST without the
 *   new key answers 201 with exactly the fields it always had; no {@code warnings}, no
 *   {@code supersededBy}.</li>
 *   <li>{@link BackwardCompatibility#plainReadHasNoNewFields} — a GET over plain
 *   comments carries no new key at all (the DTO's NON_NULL inclusion).</li>
 * </ul>
 *
 * <h2>The mutation gate (the card demands it)</h2>
 * {@link Ownership#supersedeOfForeignCommentIs403} is the mutation target: deleting the
 * ownership check in {@code WorkItemCommentService.requireSupersedeTarget} makes exactly
 * this test red (a stranger's comment becomes supersedeable). The evidence file records
 * the run.
 *
 * <h2>Rule 5b / Security</h2>
 * Same shared-H2 discipline and the same fake-credential shape as
 * {@code WorkItemCommentIntegrationTest}: {@code addFilters = false}, the credential is
 * installed in the SecurityContext in the shape {@code JwtAuthenticationFilter}
 * produces for a {@code w4a_} token, and no request names an actor in a body.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-243: supersede + substitution warnings on work item comments")
class WorkItemCommentSupersedeIntegrationTest {

    private static final String OWNER = "w243_owner";
    private static final String STRANGER = "w243_stranger";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private WorkItemCommentRepository workItemCommentRepository;

    @Autowired
    private ProjectActorRepository projectActorRepository;

    @Autowired
    private ProjectPermissionRepository projectPermissionRepository;

    @Autowired
    private ApiTokenRepository apiTokenRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long ownerActorId;
    private Long strangerActorId;
    private Long publicProjectId;

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);

        ownerActorId = saveActor("w243-agent", OWNER).getId();
        strangerActorId = saveActor("w243-stranger-agent", STRANGER).getId();

        publicProjectId = projectService.createProject(
                ProjectCreateDTO.builder().name("W243 Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), OWNER).getId();
        // The stranger may write comments in this project (worker) — that is what makes
        // the ownership test meaningful: the 403 is about WHO WROTE the target comment,
        // not about project access.
        addProjectActor(publicProjectId, strangerActorId, ProjectActor.ROLE_WORKER);

        authenticate(OWNER, ownerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children before parents, same order as WorkItemCommentIntegrationTest. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, STRANGER)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
    }

    // ── Fixtures (same shapes as WorkItemCommentIntegrationTest) ─────────────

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
        actor.setOwnerUserId(userRepository.findByUsername(ownerUsername).orElseThrow().getId());
        return actorRepository.save(actor);
    }

    private void addProjectActor(Long projectId, Long actorId, String role) {
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId)
                .actorId(actorId)
                .role(role)
                .build());
    }

    private void authenticate(String username, Long actorId) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L,
                userRepository.findByUsername(username).orElseThrow().getId(), actorId,
                List.of("read", "write")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Long createItem() throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", publicProjectId);
        body.put("title", "W243 item");
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("id").asLong();
    }

    /** POST one comment; returns the parsed JSON of whatever status came back. */
    private JsonNode postCommentJson(Long itemId, Map<String, Object> body) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
        lastStatus = result.getResponse().getStatus();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private int lastStatus;

    private Map<String, Object> comment(String kind, String text, Map<String, Object> payload) {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("body", text);
        if (payload != null) {
            body.put("payload", payload);
        }
        return body;
    }

    private Long postValidComment(Long itemId, String kind, String text, Map<String, Object> payload)
            throws Exception {
        JsonNode created = postCommentJson(itemId, comment(kind, text, payload));
        assertThat(lastStatus).isEqualTo(201);
        return created.get("id").asLong();
    }

    private JsonNode commentNodeInList(Long itemId, Long commentId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode content = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("content");
        for (JsonNode node : content) {
            if (node.get("id").asLong() == commentId) {
                return node;
            }
        }
        throw new AssertionError("comment " + commentId + " not found in the list of item " + itemId);
    }

    // ── The supersede flow over REST ─────────────────────────────────────────

    @Nested
    @DisplayName("supersede via payload key supersedes_comment_id")
    class Supersede {

        @Test
        @DisplayName("a supersede comment is written and the replaced comment gains supersededBy on read")
        void supersedeFlagsTheReplacedCommentOnRead() throws Exception {
            Long itemId = createItem();
            Long first = postValidComment(itemId, "note", "Pôvodný text s menami", null);
            Long second = postValidComment(itemId, "note", "Opravený text",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, first));

            assertThat(commentNodeInList(itemId, first).get("supersededBy").asLong()).isEqualTo(second);
            JsonNode secondNode = commentNodeInList(itemId, second);
            assertThat(secondNode.has("supersededBy")).isFalse();
            assertThat(secondNode.get("payload").get(WorkItemCommentService.SUPERSEDES_FIELD).asLong())
                    .isEqualTo(first);
        }

        @Test
        @DisplayName("the newest supersede wins when several comments replace the same one")
        void lastSupersedeWins() throws Exception {
            Long itemId = createItem();
            Long first = postValidComment(itemId, "note", "prvá verzia", null);
            postValidComment(itemId, "note", "druhá verzia",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, first));
            Long third = postValidComment(itemId, "note", "tretia verzia",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, first));

            assertThat(commentNodeInList(itemId, first).get("supersededBy").asLong()).isEqualTo(third);
        }

        @Test
        @DisplayName("superseding a comment that does not exist on this item → 422")
        void unknownTargetIs422() throws Exception {
            Long itemId = createItem();
            JsonNode error = postCommentJson(itemId, comment("note", "nahrádzam",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, 999999)));
            assertThat(lastStatus).isEqualTo(422);
            assertThat(error.toString()).contains(WorkItemCommentService.SUPERSEDES_FIELD);
        }

        @Test
        @DisplayName("superseding a comment of ANOTHER work item → 422")
        void crossItemTargetIs422() throws Exception {
            Long itemA = createItem();
            Long itemB = createItem();
            Long commentOnB = postValidComment(itemB, "note", "komentár na B", null);

            postCommentJson(itemA, comment("note", "nahrádzam z iného itemu",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, commentOnB)));
            assertThat(lastStatus).isEqualTo(422);
        }

        @Test
        @DisplayName("a non-numeric supersedes_comment_id → 422 naming the key")
        void nonNumericTargetIs422() throws Exception {
            Long itemId = createItem();
            JsonNode error = postCommentJson(itemId, comment("note", "nahrádzam",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, "päť")));
            assertThat(lastStatus).isEqualTo(422);
            assertThat(error.toString()).contains(WorkItemCommentService.SUPERSEDES_FIELD);
        }

        @Test
        @DisplayName("the supersede comment itself is an ordinary append-only comment")
        void supersedeDoesNotTouchTheTargetRow() throws Exception {
            Long itemId = createItem();
            Long first = postValidComment(itemId, "note", "pôvodný text", null);
            String bodyBefore = workItemCommentRepository.findById(first).orElseThrow().getBody();
            postValidComment(itemId, "note", "opravený text",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, first));

            assertThat(workItemCommentRepository.findById(first).orElseThrow().getBody())
                    .isEqualTo(bodyBefore);
            assertThat(commentNodeInList(itemId, first).get("body").asText()).isEqualTo(bodyBefore);
        }
    }

    // ── Ownership: the mutation gate ─────────────────────────────────────────

    @Nested
    @DisplayName("ownership of the target")
    class Ownership {

        /**
         * MUTATION TARGET (the card's gate): delete the author check in
         * {@code WorkItemCommentService.requireSupersedeTarget} and THIS test goes red —
         * a stranger's comment becomes supersedeable. Recorded in the evidence file.
         */
        @Test
        @DisplayName("superseding a comment written by ANOTHER actor → 403")
        void supersedeOfForeignCommentIs403() throws Exception {
            Long itemId = createItem();
            Long foreign = postValidComment(itemId, "note", "cudzí komentár", null);

            authenticate(STRANGER, strangerActorId);
            JsonNode error = postCommentJson(itemId, comment("note", "cudzí komentár nenahrádzam",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, foreign)));

            assertThat(lastStatus).isEqualTo(403);
            assertThat(error.toString()).contains("may supersede");
            // and the foreign comment really stayed unflagged
            assertThat(commentNodeInList(itemId, foreign).has("supersededBy")).isFalse();
        }

        @Test
        @DisplayName("the author may supersede their own comment in a project where they are only a member")
        void authorMaySupersedeOwnComment() throws Exception {
            Long itemId = createItem();
            authenticate(STRANGER, strangerActorId);
            Long own = postValidComment(itemId, "note", "môj komentár", null);
            Long corrected = postValidComment(itemId, "note", "opravený môj komentár",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, own));

            assertThat(commentNodeInList(itemId, own).get("supersededBy").asLong()).isEqualTo(corrected);
        }
    }

    // ── Warnings: advisory, never a refusal ──────────────────────────────────

    @Nested
    @DisplayName("substitution warnings in the POST response")
    class Warnings {

        @Test
        @DisplayName("a body with a substitution trace is stored unchanged AND answered with warnings")
        void traceBodyIsStoredAndWarned() throws Exception {
            Long itemId = createItem();
            String mangled = "Použil  príkaz a pomohlo.";
            JsonNode created = postCommentJson(itemId, comment("note", mangled, null));

            assertThat(lastStatus).isEqualTo(201);
            assertThat(created.get("warnings").isArray()).isTrue();
            assertThat(created.get("warnings").get(0).asText()).contains("--body-file");
            // the comment is stored EXACTLY as sent — the warning never edits or refuses
            assertThat(created.get("body").asText()).isEqualTo(mangled);
            assertThat(commentNodeInList(itemId, created.get("id").asLong()).get("body").asText())
                    .isEqualTo(mangled);
        }

        @Test
        @DisplayName("warnings appear only in the POST response, never in the read")
        void warningsAreNotStored() throws Exception {
            Long itemId = createItem();
            JsonNode created = postCommentJson(itemId, comment("note", "a  b", null));
            assertThat(created.has("warnings")).isTrue();
            assertThat(commentNodeInList(itemId, created.get("id").asLong()).has("warnings")).isFalse();
        }

        @Test
        @DisplayName("a clean body carries no warnings key at all")
        void cleanBodyCarriesNoWarningsKey() throws Exception {
            Long itemId = createItem();
            JsonNode created = postCommentJson(itemId,
                    comment("note", "Komentár bez stôp substitúcie, jedna medzera.", null));
            assertThat(lastStatus).isEqualTo(201);
            assertThat(created.has("warnings")).isFalse();
        }
    }

    // ── Backward compatibility (D-85) ────────────────────────────────────────

    @Nested
    @DisplayName("existing behavior is unchanged")
    class BackwardCompatibility {

        @Test
        @DisplayName("POST without the new key: 201 and exactly the pre-W243 fields")
        void plainPostResponseIsUnchanged() throws Exception {
            Long itemId = createItem();
            JsonNode created = postCommentJson(itemId, comment("note", "bežný komentár", null));

            assertThat(lastStatus).isEqualTo(201);
            List<String> fields = new java.util.ArrayList<>();
            created.fieldNames().forEachRemaining(fields::add);
            // The exact pre-W243 shape: payload is null here and the DTO omits nulls,
            // createdAtUtc is the WIKI4AI-221 addition. Neither supersededBy nor
            // warnings may appear.
            assertThat(fields).containsExactlyInAnyOrder(
                    "id", "workItemId", "authorActorId", "kind", "body",
                    "createdAt", "createdAtUtc");
            assertThat(created.get("kind").asText()).isEqualTo("note");
            assertThat(created.get("body").asText()).isEqualTo("bežný komentár");
            assertThat(created.get("authorActorId").asLong()).isEqualTo(ownerActorId);
        }

        @Test
        @DisplayName("GET over plain comments carries no new field")
        void plainReadHasNoNewFields() throws Exception {
            Long itemId = createItem();
            Long id = postValidComment(itemId, "note", "bežný komentár", null);

            JsonNode node = commentNodeInList(itemId, id);
            assertThat(node.has("supersededBy")).isFalse();
            assertThat(node.has("warnings")).isFalse();
        }

        @Test
        @DisplayName("the kind contracts still reject what they always rejected (422 unchanged)")
        void contractStillEnforcedNextToTheNewKey() throws Exception {
            Long itemId = createItem();
            // result without its required payload fields is still 422, even when the
            // new key is present — the new key rides alongside the contract, not over it.
            postCommentJson(itemId, comment("result", "výsledok",
                    Map.of(WorkItemCommentService.SUPERSEDES_FIELD, 1)));
            assertThat(lastStatus).isEqualTo(422);
        }
    }
}
