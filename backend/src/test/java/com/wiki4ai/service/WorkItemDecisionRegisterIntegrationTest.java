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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for WIKI4AI-229: the decision register — decisions as a queryable
 * data item instead of free text. Against the real H2 database, the real
 * {@link WorkItemCommentService}, the real
 * {@link com.wiki4ai.controller.WorkItemCommentController} (the write path is the
 * ordinary comment POST) and the real
 * {@link com.wiki4ai.controller.WorkItemDecisionController} (the new read).
 *
 * <h2>The design these tests pin down</h2>
 * A decision stays an append-only {@code kind=decision} comment (WIKI4AI-148/149 —
 * nothing here edits or deletes a row). „Nahrádza“ is the additive payload key
 * {@code supersedes_decision_id} — the same convention as {@code supersedes_comment_id}
 * (WIKI4AI-243) and {@code retracts_comment_id} (WIKI4AI-217) — and „čo platí dnes“ is
 * derived at read time by {@code GET /work-items/{id}/decisions}: every decision is
 * annotated {@code decisionStatus: current | superseded}, a superseded one carries
 * {@code supersededByDecision}, retracted decisions are absent from the feed, and
 * {@code current=true} leaves exactly what stands now. No migration, no new column.
 *
 * <h2>The card's three acceptance conditions</h2>
 * <ul>
 *   <li>(a) {@link Acceptance#retractedDecisionIsAbsentFromTheFeed} — a retracted
 *   decision is not in the register, with or without {@code current=true}.</li>
 *   <li>(b) {@link Acceptance#supersededDecisionShowsItsSuccessor} — the replaced
 *   decision names its successor; the chain test extends it to A→B→C.</li>
 *   <li>(c) {@link BackwardCompatibility#commentsResponseCarriesNoDecisionFields} —
 *   {@code GET .../comments} stays structurally untouched: the two new fields appear
 *   only on the new endpoint (D-85).</li>
 * </ul>
 *
 * <h2>The mutation gate (the card demands four)</h2>
 * <ul>
 *   <li>retracted-exclusion removed in {@code listDecisions} →
 *   {@link Acceptance#retractedDecisionIsAbsentFromTheFeed}</li>
 *   <li>supersede scan broken (empty map) →
 *   {@link Acceptance#chainOfSupersedesLeavesExactlyTheLast}</li>
 *   <li>decision fields leaking into {@code convertToDTO} →
 *   {@link BackwardCompatibility#commentsResponseCarriesNoDecisionFields}</li>
 *   <li>author-or-admin check removed in {@code requireSupersedeDecisionTarget} →
 *   {@link Permissions#strangerCannotSupersedeForeignDecision}</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-229: decision register — supersede, current feed, audit kept")
class WorkItemDecisionRegisterIntegrationTest {

    private static final String OWNER = "w229_owner";
    private static final String STRANGER = "w229_stranger";
    private static final String ADMIN = "w229_admin";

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
    private Long adminActorId;
    private Long publicProjectId;

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveUser(ADMIN, Role.ADMIN);

        ownerActorId = saveActor("w229-agent", OWNER).getId();
        strangerActorId = saveActor("w229-stranger-agent", STRANGER).getId();
        adminActorId = saveActor("w229-admin-agent", ADMIN).getId();

        publicProjectId = projectService.createProject(
                ProjectCreateDTO.builder().name("W229 Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), OWNER).getId();
        // The stranger is a worker here: the 403 on a foreign decision is about WHO
        // WROTE the target, not about project access.
        addProjectActor(publicProjectId, strangerActorId, ProjectActor.ROLE_WORKER);
        addProjectActor(publicProjectId, adminActorId, ProjectActor.ROLE_WORKER);

        authenticate(OWNER, ownerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** Children before parents, same order as the retract IT. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, STRANGER, ADMIN)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
    }

    // ── Fixtures (same shapes as the retract IT) ──────────────────────────────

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
        authenticate(username, actorId, List.of("read", "write"));
    }

    /**
     * WIKI4AI-141: the ADMIN-role branch of this gate now requires a human session or
     * the full {@code admin} scope. The test keeps the agent-bound shape — the audit
     * trail names the acting agent — and carries the scope that replaced the inherited role.
     */
    private void authenticate(String username, Long actorId, List<String> scopes) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L,
                userRepository.findByUsername(username).orElseThrow().getId(), actorId,
                scopes));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Long createItem() throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", publicProjectId);
        body.put("title", "W229 item");
        MvcResult result = mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    /** POST a comment; returns its id. kind=decision payloads carry what/why/applies_to. */
    private Long postComment(Long itemId, String kind, String text,
                             Map<String, Object> payload) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("body", text);
        if (payload != null) {
            body.put("payload", payload);
        }
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
        lastStatus = result.getResponse().getStatus();
        JsonNode id = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id");
        // An error response (403/422) carries no id — the callers that assert on
        // lastStatus read the status, not the id.
        return id == null ? null : id.asLong();
    }

    private int lastStatus;

    private Long postDecision(Long itemId, String what, Long supersedesDecisionId) throws Exception {
        Map<String, Object> payload = new HashMap<>();
        payload.put("what", what);
        payload.put("why", "because the card says every decision states why");
        payload.put("applies_to", "the wiki4ai coordination layer");
        if (supersedesDecisionId != null) {
            payload.put("supersedes_decision_id", supersedesDecisionId);
        }
        return postComment(itemId, "decision", what, payload);
    }

    /** GET /work-items/{id}/decisions + optional query; parsed JSON of whatever came back. */
    private JsonNode decisions(Long itemId, String query) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/decisions"
                        + (query == null ? "" : query)))
                .andReturn();
        lastStatus = result.getResponse().getStatus();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private List<JsonNode> feedContent(JsonNode page) {
        List<JsonNode> out = new ArrayList<>();
        page.get("content").forEach(out::add);
        return out;
    }

    private JsonNode feedEntry(JsonNode page, long commentId) {
        for (JsonNode node : feedContent(page)) {
            if (node.get("id").asLong() == commentId) {
                return node;
            }
        }
        return null;
    }

    private JsonNode commentsJson(Long itemId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /** Field names of a JSON node, sorted — for shape assertions. */
    private TreeSet<String> fieldNames(JsonNode node) {
        TreeSet<String> names = new TreeSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    // ── The card's acceptance ─────────────────────────────────────────────────

    @Nested
    @DisplayName("AC of the card")
    class Acceptance {

        /**
         * Acceptance (a): a retracted decision is not in „čo platí dnes“. The
         * retraction itself is WIKI4AI-217's retract — the register simply refuses to
         * present a withdrawn statement as standing. MUTATION TARGET (i): remove the
         * retracted exclusion in listDecisions and this test fails.
         */
        @Test
        @DisplayName("(a) a retracted decision is absent from the register, current or not")
        void retractedDecisionIsAbsentFromTheFeed() throws Exception {
            Long itemId = createItem();
            long decision = postDecision(itemId, "CI runs on runner X", null);

            // Before the retraction it IS in the feed, current.
            assertThat(feedEntry(decisions(itemId, null), decision))
                    .isNotNull();

            mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments/" + decision
                            + "/retract")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"reason\":\"the runner was wrong\"}"))
                    .andExpect(status().isOk());

            JsonNode all = decisions(itemId, null);
            assertThat(feedEntry(all, decision))
                    .as("the card: the feed returns only non-retracted decisions")
                    .isNull();
            JsonNode current = decisions(itemId, "?current=true");
            assertThat(feedEntry(current, decision))
                    .as("current=true cannot resurrect a retracted decision either")
                    .isNull();

            // The audit keeps it: GET /comments still shows it, retracted (WIKI4AI-217).
            JsonNode inComments = null;
            for (JsonNode node : commentsJson(itemId).get("content")) {
                if (node.get("id").asLong() == decision) {
                    inComments = node;
                }
            }
            assertThat(inComments).isNotNull();
            assertThat(inComments.get("retracted").asBoolean()).isTrue();
        }

        /**
         * Acceptance (b): the replaced decision shows its successor, and the successor
         * is what stands.
         */
        @Test
        @DisplayName("(b) a superseded decision names the decision that replaced it")
        void supersededDecisionShowsItsSuccessor() throws Exception {
            Long itemId = createItem();
            long first = postDecision(itemId, "we deploy with Docker Compose", null);
            long second = postDecision(itemId, "we deploy with dockge", first);

            JsonNode page = decisions(itemId, null);

            JsonNode replaced = feedEntry(page, first);
            assertThat(replaced).isNotNull();
            assertThat(replaced.get("decisionStatus").asText()).isEqualTo("superseded");
            assertThat(replaced.get("supersededByDecision").asLong()).isEqualTo(second);

            JsonNode successor = feedEntry(page, second);
            assertThat(successor).isNotNull();
            assertThat(successor.get("decisionStatus").asText()).isEqualTo("current");
            assertThat(successor.has("supersededByDecision")).isFalse();

            // current=true: exactly the successor.
            JsonNode current = decisions(itemId, "?current=true");
            assertThat(feedContent(current)).hasSize(1);
            assertThat(feedEntry(current, second)).isNotNull();
        }

        /**
         * The chain the card's mutation (ii) attacks: A→B→C. Every link is derived
         * independently, so the current view is exactly C and each link names its
         * next. Break the supersede scan and this fails.
         */
        @Test
        @DisplayName("a chain A→B→C leaves exactly C standing, each link naming its next")
        void chainOfSupersedesLeavesExactlyTheLast() throws Exception {
            Long itemId = createItem();
            long a = postDecision(itemId, "decision A", null);
            long b = postDecision(itemId, "decision B", a);
            long c = postDecision(itemId, "decision C", b);

            JsonNode page = decisions(itemId, null);
            assertThat(feedEntry(page, a).get("supersededByDecision").asLong()).isEqualTo(b);
            assertThat(feedEntry(page, b).get("supersededByDecision").asLong()).isEqualTo(c);
            assertThat(feedEntry(page, c).get("decisionStatus").asText()).isEqualTo("current");

            JsonNode current = decisions(itemId, "?current=true");
            assertThat(feedContent(current))
                    .as("the register resolves the chain to its last link")
                    .hasSize(1);
            assertThat(feedEntry(current, c)).isNotNull();
        }

        @Test
        @DisplayName("the newest supersede of a target wins (append-only allows a second correction)")
        void newestSupersedeWins() throws Exception {
            Long itemId = createItem();
            long target = postDecision(itemId, "original decision", null);
            long firstCorrection = postDecision(itemId, "first correction", target);
            long secondCorrection = postDecision(itemId, "second correction", target);

            JsonNode replaced = feedEntry(decisions(itemId, null), target);
            assertThat(replaced.get("supersededByDecision").asLong())
                    .as("the newest statement is the one a reader wants pointed at")
                    .isEqualTo(secondCorrection);
            // Both corrections stand on their own until replaced.
            assertThat(feedEntry(decisions(itemId, "?current=true"), firstCorrection)).isNotNull();
            assertThat(feedEntry(decisions(itemId, "?current=true"), secondCorrection)).isNotNull();
            assertThat(firstCorrection).isNotEqualTo(secondCorrection);
        }
    }

    // ── Permissions (mutation target iv) ──────────────────────────────────────

    @Nested
    @DisplayName("Who may supersede a decision")
    class Permissions {

        /**
         * MUTATION TARGET (iv): remove the author-or-admin block in
         * requireSupersedeDecisionTarget and this test fails — a worker who is a
         * project member but not the decision's author could rewrite somebody else's
         * decision.
         */
        @Test
        @DisplayName("a stranger worker cannot supersede a decision written by another actor")
        void strangerCannotSupersedeForeignDecision() throws Exception {
            Long itemId = createItem();
            long foreign = postDecision(itemId, "the owner's decision", null);

            authenticate(STRANGER, strangerActorId);
            postDecision(itemId, "the stranger's rewrite", foreign);
            assertThat(lastStatus)
                    .as("replacing a decision is author-or-ADMIN, not project membership")
                    .isEqualTo(403);

            // And the register is untouched: the foreign decision still stands.
            JsonNode entry = feedEntry(decisions(itemId, "?current=true"), foreign);
            assertThat(entry).isNotNull();
            assertThat(entry.get("decisionStatus").asText()).isEqualTo("current");
        }

        @Test
        @DisplayName("an ADMIN user may supersede a decision written by somebody else")
        void adminCanSupersedeForeignDecision() throws Exception {
            Long itemId = createItem();
            long foreign = postDecision(itemId, "the owner's decision", null);

            authenticate(ADMIN, adminActorId, List.of("read", "write", "admin"));
            long replacement = postDecision(itemId, "the admin's correction", foreign);
            assertThat(lastStatus).isEqualTo(201);

            authenticate(OWNER, ownerActorId);
            JsonNode replaced = feedEntry(decisions(itemId, null), foreign);
            assertThat(replaced.get("decisionStatus").asText()).isEqualTo("superseded");
            assertThat(replaced.get("supersededByDecision").asLong()).isEqualTo(replacement);
        }
    }

    // ── The payload key's contract ────────────────────────────────────────────

    @Nested
    @DisplayName("supersedes_decision_id is a payload key with a contract")
    class Contract {

        @Test
        @DisplayName("only a decision comment may carry the key")
        void keyOnNonDecisionKindIs422() throws Exception {
            Long itemId = createItem();
            long decision = postDecision(itemId, "a decision", null);

            Map<String, Object> payload = new HashMap<>();
            payload.put("supersedes_decision_id", decision);
            postComment(itemId, "note", "a note cannot replace a decision", payload);
            assertThat(lastStatus).isEqualTo(422);
        }

        @Test
        @DisplayName("the target must be a decision comment of this item")
        void targetMustBeADecisionOnThisItem() throws Exception {
            Long itemId = createItem();
            long note = postComment(itemId, "note", "not a decision", null);
            Long otherItem = createItem();
            long elsewhere = postDecision(otherItem, "decision on another item", null);

            Map<String, Object> payload = new HashMap<>();
            payload.put("what", "rewrite");
            payload.put("why", "why");
            payload.put("applies_to", "scope");

            for (long bad : new long[]{note, elsewhere, 999_999L}) {
                payload.put("supersedes_decision_id", bad);
                postComment(itemId, "decision", "rewrite of " + bad, payload);
                assertThat(lastStatus)
                        .as("target %s is not a decision of this work item", bad)
                        .isEqualTo(422);
            }
        }

        @Test
        @DisplayName("a non-numeric or non-positive id is 422, the understood-but-unsatisfiable payload")
        void nonNumericIdIs422() throws Exception {
            Long itemId = createItem();
            Map<String, Object> payload = new HashMap<>();
            payload.put("what", "rewrite");
            payload.put("why", "why");
            payload.put("applies_to", "scope");
            payload.put("supersedes_decision_id", "seven");
            postComment(itemId, "decision", "rewrite", payload);
            assertThat(lastStatus).isEqualTo(422);
        }

        @Test
        @DisplayName("the decision contract still applies next to the key: no 'why' is 422")
        void decisionContractStillRequired() throws Exception {
            Long itemId = createItem();
            long first = postDecision(itemId, "first", null);
            Map<String, Object> payload = new HashMap<>();
            payload.put("what", "rewrite");
            payload.put("applies_to", "scope");
            payload.put("supersedes_decision_id", first);
            postComment(itemId, "decision", "rewrite", payload);
            assertThat(lastStatus).isEqualTo(422);
        }
    }

    // ── Cycle rule (the card's „cyklus v reťazci supersedes → 422“) ───────────

    @Nested
    @DisplayName("A supersede chain stays a chain")
    class Cycles {

        /**
         * Plant the edge no door can write: point an OLDER decision at a NEWER one,
         * closing a loop a→b→a. This simulates exactly what the guard defends
         * against — register data that did not come through {@code create()} (a
         * hand-edited row, a future write path) — and nothing else.
         */
        private void plantClosingEdge(long olderId, long newerId) throws Exception {
            String payload = jdbcTemplate.queryForObject(
                    "SELECT payload FROM work_item_comments WHERE id = ?", String.class, olderId);
            Map<String, Object> map = objectMapper.readValue(payload,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            map.put("supersedes_decision_id", newerId);
            jdbcTemplate.update("UPDATE work_item_comments SET payload = ? WHERE id = ?",
                    objectMapper.writeValueAsString(map), olderId);
        }

        @Test
        @DisplayName("superseding into a planted cycle is 422 and stores nothing")
        void supersedeIntoAPlantedCycleIs422() throws Exception {
            Long itemId = createItem();
            long a = postDecision(itemId, "decision A", null);
            long b = postDecision(itemId, "decision B", a);
            plantClosingEdge(a, b); // the loop: a → b → a

            Long c = postDecision(itemId, "decision C", a);
            assertThat(lastStatus)
                    .as("the chain a→b→a has no terminal; attaching to it is unsatisfiable")
                    .isEqualTo(422);
            assertThat(c).isNull();

            // Nothing was stored: the feed is still exactly the two planted decisions.
            JsonNode page = decisions(itemId, null);
            assertThat(feedContent(page)).hasSize(2);
            assertThat(feedEntry(page, a)).isNotNull();
            assertThat(feedEntry(page, b)).isNotNull();
        }

        @Test
        @DisplayName("a planted cycle still serves a readable feed — no hang, no 500")
        void plantedCycleDegradesVisiblyOnRead() throws Exception {
            Long itemId = createItem();
            long a = postDecision(itemId, "decision A", null);
            long b = postDecision(itemId, "decision B", a);
            plantClosingEdge(a, b);

            JsonNode page = decisions(itemId, null);
            assertThat(lastStatus).isEqualTo(200);
            // Both links claim a successor, so neither is current — the register
            // says so visibly instead of looping or lying.
            assertThat(feedEntry(page, a).get("supersededByDecision").asLong()).isEqualTo(b);
            assertThat(feedEntry(page, b).get("supersededByDecision").asLong()).isEqualTo(a);
            assertThat(feedContent(decisions(itemId, "?current=true"))).isEmpty();
        }

        @Test
        @DisplayName("a longer planted loop (a→b→c→a) is refused too")
        void longerPlantedLoopIsRefused() throws Exception {
            Long itemId = createItem();
            long a = postDecision(itemId, "decision A", null);
            long b = postDecision(itemId, "decision B", a);
            long c = postDecision(itemId, "decision C", b);
            plantClosingEdge(a, c); // c → a closes the loop

            postDecision(itemId, "decision D", b);
            assertThat(lastStatus).isEqualTo(422);
        }

        @Test
        @DisplayName("the guard does not fire on legitimate chains and competing corrections")
        void chainsAndCorrectionsStayLegal() throws Exception {
            Long itemId = createItem();
            long a = postDecision(itemId, "decision A", null);
            long b = postDecision(itemId, "decision B", a);
            long c = postDecision(itemId, "decision C", b);
            long d = postDecision(itemId, "decision D", a); // competing correction of A
            assertThat(lastStatus).isEqualTo(201);
            JsonNode current = decisions(itemId, "?current=true");
            assertThat(feedContent(current)).hasSize(2); // C and D both stand
            assertThat(feedEntry(current, c)).isNotNull();
            assertThat(feedEntry(current, d)).isNotNull();
        }
    }

    // ── Backward compatibility (D-85, the card's hardest rule) ───────────────

    @Nested
    @DisplayName("D-85: nothing existing changes shape")
    class BackwardCompatibility {

        /**
         * Acceptance (c) and MUTATION TARGET (iii): if the decision fields were set in
         * convertToDTO (or NON_NULL were dropped), the decision node of GET /comments
         * would grow keys and this test fails. The two W229 fields appear ONLY on the
         * decisions endpoint.
         */
        @Test
        @DisplayName("(c) GET /comments carries no decision-register fields, even after supersede")
        void commentsResponseCarriesNoDecisionFields() throws Exception {
            Long itemId = createItem();
            long first = postDecision(itemId, "we use H2 in tests", null);
            postDecision(itemId, "we use postgres in tests", first);

            JsonNode page = commentsJson(itemId);

            // The Page envelope is the one the comments endpoint always had.
            assertThat(fieldNames(page))
                    .contains("content", "totalElements", "number", "size");

            JsonNode decision = null;
            for (JsonNode node : page.get("content")) {
                if (node.get("id").asLong() == first) {
                    decision = node;
                }
            }
            assertThat(decision).isNotNull();
            assertThat(fieldNames(decision))
                    .as("the legacy comment JSON is byte-for-byte the pre-W229 shape")
                    .containsExactlyInAnyOrder("id", "workItemId", "authorActorId", "kind",
                            "body", "payload", "createdAt", "createdAtUtc");
            assertThat(decision.has("decisionStatus")).isFalse();
            assertThat(decision.has("supersededByDecision")).isFalse();
        }

        @Test
        @DisplayName("the decisions endpoint reuses the Page envelope and the comment fields")
        void decisionsEndpointShapeIsThePageEnvelope() throws Exception {
            Long itemId = createItem();
            long decision = postDecision(itemId, "a plain decision", null);

            JsonNode page = decisions(itemId, null);
            assertThat(fieldNames(page))
                    .contains("content", "totalElements", "number", "size");
            JsonNode entry = feedEntry(page, decision);
            assertThat(entry.get("kind").asText()).isEqualTo("decision");
            assertThat(entry.get("payload").get("what").asText()).isEqualTo("a plain decision");
            assertThat(entry.get("createdAtUtc").asText()).isNotBlank();
        }

        @Test
        @DisplayName("an invalid current value is 400 naming the parameter")
        void invalidCurrentValueIs400() throws Exception {
            Long itemId = createItem();
            decisions(itemId, "?current=maybe");
            assertThat(lastStatus).isEqualTo(400);
        }

        @Test
        @DisplayName("a missing item is 404 on the decisions endpoint, same as comments")
        void missingItemIs404() throws Exception {
            decisions(999_999L, null);
            assertThat(lastStatus).isEqualTo(404);
        }
    }
}
