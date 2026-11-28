package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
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
 * Integration tests for the coordination ergonomics of WIKI4AI-263 — the four fixes for
 * the MyHood incident of 2026-11-24 (projekt 128):
 *
 * <ol>
 *   <li><b>question defaults that execute privileged actions</b> — a question whose
 *   {@code default_if_no_answer} names a merge / deploy / host change gets an advisory
 *   warning and the read-only flag {@code defaultRequiresPolicy} at creation (the
 *   incident: question 1290's default was a fast-lane merge on a review-required path);</li>
 *   <li><b>citing an open question without closing it</b> — a comment that references
 *   {@code #<id>} of an open question of the same item gets an advisory naming the
 *   closure door ({@code answers_question_id});</li>
 *   <li><b>epics in the dependency graph</b> — a native dependsOn edge onto an
 *   epic-shaped item gets an advisory ({@code EPIC_DEPENDENCY}) recommending the soft
 *   {@code after:<ref>} label, and an ADMIN can close an epic from 'ready' in one call
 *   with an automatic result comment, while a non-admin's ready→done stays the 409 it
 *   was;</li>
 *   <li><b>reading a comment by its id alone</b> — {@code GET /api/v1/comments/{id}},
 *   with the same access rule as the nested read and no id oracle.</li>
 * </ol>
 *
 * <h2>Style</h2>
 * Same harness as {@code WorkItemCommentIntegrationTest}: real H2, real services, real
 * controllers, authentication in the shape {@code JwtAuthenticationFilter} produces for
 * a {@code w4a_} token, Rule 5b cleaning before AND after every test (children first —
 * including {@code work_item_dependencies}, which this class writes).
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("Coordination ergonomics (WIKI4AI-263): question defaults, citations, epics, flat comment read")
class WorkItemCoordinationErgonomicsIntegrationTest {

    private static final String OWNER = "erg_owner";
    private static final String STRANGER = "erg_stranger";
    private static final String ADMIN = "erg_admin";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemRepository workItemRepository;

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
    private Long adminActorId;
    private Long strangerActorId;
    private Long publicProjectId;
    private Long strangerPublicProjectId;
    private Long strangerPrivateProjectId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        saveUser(ADMIN, Role.ADMIN);

        ownerActorId = saveActor("erg-owner-agent", OWNER).getId();
        adminActorId = saveActor("erg-admin-agent", ADMIN).getId();
        strangerActorId = saveActor("erg-stranger-agent", STRANGER).getId();

        publicProjectId = createProject("ERG Public", Project.VISIBILITY_PUBLIC, OWNER);
        strangerPublicProjectId = createProject("ERG Stranger Public", Project.VISIBILITY_PUBLIC, STRANGER);
        strangerPrivateProjectId = createProject("ERG Stranger Private", Project.VISIBILITY_PRIVATE, STRANGER);

        authenticate(OWNER, ownerActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comment_mentions");
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_dependencies");
        jdbcTemplate.execute("DELETE FROM work_item_changes");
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

    // ── Fixtures (same shape as WorkItemCommentIntegrationTest) ────────────────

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

    private Long createProject(String name, String visibility, String username) {
        return projectService.createProject(
                ProjectCreateDTO.builder().name(name).visibility(visibility).build(), username).getId();
    }

    private void authenticate(String username, Long actorId) {
        authenticate(username, actorId, List.of("read", "write"));
    }

    /**
     * WIKI4AI-141: the ADMIN-role branch of {@code adminCloseFromReady} now requires a
     * human session or the full {@code admin} scope — the epic-close tests keep the
     * agent-bound shape (the automatic result comment names the agent) and carry the
     * scope that replaced the inherited role.
     */
    private void authenticate(String username, Long actorId, List<String> scopes) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L,
                userRepository.findByUsername(username).orElseThrow().getId(), actorId,
                scopes));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Long createItem(String title, Long projectId) throws Exception {
        return createItem(title, projectId, null);
    }

    private Long createItem(String title, Long projectId, List<String> labels) throws Exception {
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

    private Long createItemInPublic(String title) throws Exception {
        return createItem(title, publicProjectId);
    }

    private MvcResult putItem(Long itemId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    private MvcResult postComment(Long itemId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    private JsonNode jsonOf(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    /** A question with the three required contract fields; the default is the caller's. */
    private Map<String, Object> questionBody(String text, String defaultIfNoAnswer) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("blocking", true);
        payload.put("deadline", "2026-12-31T18:00:00Z");
        payload.put("default_if_no_answer", defaultIfNoAnswer);
        return commentBody("question", text, payload);
    }

    private Map<String, Object> decisionBody(String what, String why, String appliesTo,
                                             Map<String, Object> extraPayload) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("what", what);
        payload.put("why", why);
        payload.put("applies_to", appliesTo);
        if (extraPayload != null) {
            payload.putAll(extraPayload);
        }
        return commentBody("decision", what, payload);
    }

    private Map<String, Object> commentBody(String kind, String text, Map<String, Object> payload) {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("body", text);
        if (payload != null) {
            body.put("payload", payload);
        }
        return body;
    }

    private String projectSlug(Long projectId) {
        return projectRepository.findById(projectId).orElseThrow().getSlug();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 1. A question default that performs a privileged action (incident: question
    //    1290's default was a fast-lane merge on a review-required path)
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("WIKI4AI-263 (1): question default with merge/deploy/host-change")
    class QuestionDefaultPolicy {

        @Test
        void mergeDefaultWarnsAtCreationAndFlagsTheResponse() throws Exception {
            Long itemId = createItemInPublic("ERG merge-default item");

            MvcResult created = postComment(itemId, questionBody(
                    "Mám zlúčiť BE !64 sám (fast lane), alebo počkať na review?",
                    "M1 zlúči BE !64 sám (fast lane)"));

            assertThat(created.getResponse().getStatus()).isEqualTo(201);
            JsonNode node = jsonOf(created);
            assertThat(node.has("warnings")).as("advisory warnings present").isTrue();
            assertThat(node.get("warnings").toString())
                    .contains(QuestionDefaultPolicyWarnings.TOKEN)
                    .contains("auto_approval_policy");
            assertThat(node.get("defaultRequiresPolicy").asBoolean()).isTrue();
        }

        @Test
        void deployAndHostChangeDefaultsWarnToo() throws Exception {
            Long itemId = createItemInPublic("ERG deploy-default item");

            JsonNode deploy = jsonOf(postComment(itemId, questionBody(
                    "Nasadíme fix dnes, alebo zajtra?", "nasadím produkciu sám")));
            assertThat(deploy.get("warnings").toString()).contains(QuestionDefaultPolicyWarnings.TOKEN);
            assertThat(deploy.get("defaultRequiresPolicy").asBoolean()).isTrue();

            JsonNode host = jsonOf(postComment(itemId, questionBody(
                    "Reštartovať runner?", "rebootnem runner sama")));
            assertThat(host.get("warnings").toString()).contains(QuestionDefaultPolicyWarnings.TOKEN);
        }

        @Test
        void benignDefaultStaysByteIdenticalToBefore() throws Exception {
            Long itemId = createItemInPublic("ERG benign-default item");

            MvcResult created = postComment(itemId, questionBody(
                    "Ktorú variantu použiť?", "pokračujem najjednoduchšou variantou"));

            assertThat(created.getResponse().getStatus()).isEqualTo(201);
            JsonNode node = jsonOf(created);
            assertThat(node.has("warnings")).as("no warnings for a benign default").isFalse();
            assertThat(node.has("defaultRequiresPolicy"))
                    .as("flag absent, not false — the response is what it was").isFalse();
        }

        @Test
        void warningNeverRefusesTheQuestion() throws Exception {
            Long itemId = createItemInPublic("ERG refused? item");

            MvcResult created = postComment(itemId, questionBody(
                    "Dilema", "zlúčím to sám"));

            assertThat(created.getResponse().getStatus())
                    .as("advisory, never a refusal").isEqualTo(201);
            assertThat(workItemCommentRepository.findById(jsonOf(created).get("id").asLong()))
                    .as("the question is stored exactly as sent").isPresent();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 2. A decision answering a question closes it (the backend door already
    //    existed; the card's AC is that the closure is visible in the project's
    //    open-question list)
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("WIKI4AI-263 (2): decision answers_question_id closes the question")
    class DecisionAnswersQuestion {

        @Test
        void answeredQuestionLeavesTheOpenList() throws Exception {
            Long itemId = createItemInPublic("ERG question item");
            long questionId = jsonOf(postComment(itemId, questionBody(
                    "Zlúčiť BE !64 sám?", "zlúčím sám (fast lane)"))).get("id").asLong();

            // open before the answer
            JsonNode openBefore = jsonOf(mockMvc.perform(get(
                    "/api/v1/projects/" + projectSlug(publicProjectId) + "/questions?state=open"))
                    .andExpect(status().isOk()).andReturn());
            assertThat(openBefore.toString()).contains("\"id\":" + questionId);

            MvcResult answer = postComment(itemId, decisionBody(
                    "NE — zlúči sa až po review", "prísna cesta D-47", "BE !64",
                    Map.of("answers_question_id", questionId)));
            assertThat(answer.getResponse().getStatus()).isEqualTo(201);
            long answerId = jsonOf(answer).get("id").asLong();
            assertThat(jsonOf(answer).get("answersQuestionId").asLong()).isEqualTo(questionId);

            // open after the answer: gone. answered: present with the answer id.
            JsonNode openAfter = jsonOf(mockMvc.perform(get(
                    "/api/v1/projects/" + projectSlug(publicProjectId) + "/questions?state=open"))
                    .andExpect(status().isOk()).andReturn());
            assertThat(openAfter.toString()).doesNotContain("\"id\":" + questionId);
            JsonNode answered = jsonOf(mockMvc.perform(get(
                    "/api/v1/projects/" + projectSlug(publicProjectId) + "/questions?state=answered"))
                    .andExpect(status().isOk()).andReturn());
            assertThat(answered.toString()).contains("\"id\":" + questionId);
            assertThat(answered.toString()).contains("\"answeredByCommentId\":" + answerId);
        }

        @Test
        void answeringANoteIsA422() throws Exception {
            Long itemId = createItemInPublic("ERG bad answer target");
            long noteId = jsonOf(postComment(itemId,
                    commentBody("note", "len poznámka", null))).get("id").asLong();

            MvcResult result = postComment(itemId, decisionBody(
                    "D", "W", "A", Map.of("answers_question_id", noteId)));
            assertThat(result.getResponse().getStatus()).isEqualTo(422);
        }

        @Test
        void answeringAQuestionOfAnotherItemIsA422() throws Exception {
            Long itemA = createItemInPublic("ERG item A");
            Long itemB = createItemInPublic("ERG item B");
            long questionOnB = jsonOf(postComment(itemB, questionBody(
                    "Otázka na B", "nepokračujem"))).get("id").asLong();

            MvcResult result = postComment(itemA, decisionBody(
                    "D", "W", "A", Map.of("answers_question_id", questionOnB)));
            assertThat(result.getResponse().getStatus()).isEqualTo(422);
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 3. A comment citing '#<id>' of an open question without closing it
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("WIKI4AI-263 (3): citing an open question is advisory, not a refusal")
    class CitedOpenQuestion {

        @Test
        void noteCitingOpenQuestionGetsAdvisory() throws Exception {
            Long itemId = createItemInPublic("ERG citation item");
            long questionId = jsonOf(postComment(itemId, questionBody(
                    "Použiť rýchlu cestu?", "nepoužijem"))).get("id").asLong();

            MvcResult note = postComment(itemId, commentBody("note",
                    "Diskusia k #" + questionId + ": review je potrebný, D-47.", null));

            assertThat(note.getResponse().getStatus()).isEqualTo(201);
            JsonNode node = jsonOf(note);
            assertThat(node.has("warnings")).isTrue();
            assertThat(node.get("warnings").toString())
                    .contains(WorkItemCommentService.CITED_OPEN_QUESTION_TOKEN)
                    .contains("answers_question_id=" + questionId);
        }

        @Test
        void citingANonexistentIdStaysSilent() throws Exception {
            Long itemId = createItemInPublic("ERG phantom citation item");

            MvcResult note = postComment(itemId, commentBody("note",
                    "Pozri #999999999 — určite to súvisí.", null));

            assertThat(jsonOf(note).has("warnings"))
                    .as("no warning for an id that names no question").isFalse();
        }

        @Test
        void citingAnAnsweredQuestionStaysSilent() throws Exception {
            Long itemId = createItemInPublic("ERG answered citation item");
            long questionId = jsonOf(postComment(itemId, questionBody(
                    "Hotovo?", "nie"))).get("id").asLong();
            postComment(itemId, decisionBody("Uzavreté", "rozhodol owner", "A",
                    Map.of("answers_question_id", questionId)));

            MvcResult note = postComment(itemId, commentBody("note",
                    "Nadväzujem na #" + questionId + ".", null));

            assertThat(jsonOf(note).has("warnings")).isFalse();
        }

        @Test
        void theAnsweringDecisionItselfStaysSilent() throws Exception {
            Long itemId = createItemInPublic("ERG self citation item");
            long questionId = jsonOf(postComment(itemId, questionBody(
                    "Rozhodnutie?", "nechám na ownera"))).get("id").asLong();

            Map<String, Object> body = decisionBody("Áno, po review", "D-47", "A",
                    Map.of("answers_question_id", questionId));
            body.put("body", "Uzavieram otázku #" + questionId + " — rozhodnutie nižšie.");

            MvcResult decision = postComment(itemId, body);
            assertThat(decision.getResponse().getStatus()).isEqualTo(201);
            assertThat(jsonOf(decision).has("warnings"))
                    .as("the closure names its own question; that is not the gap")
                    .isFalse();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 4. Epics in the dependency graph: advisory on the edge, admin close in one
    //    call, non-admin unchanged
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("WIKI4AI-263 (4): epic edges warn; ADMIN closes an epic from ready")
    class EpicHandling {

        private MvcResult addDependency(Long itemId, Long targetId) throws Exception {
            return mockMvc.perform(post("/api/v1/work-items/" + itemId + "/dependencies")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("dependsOn", List.of(targetId)))))
                    .andReturn();
        }

        @Test
        void edgeOntoLabelledEpicWarnsAndStillCreatesTheEdge() throws Exception {
            Long epicId = createItem("ERG epic (label)", publicProjectId, List.of("kind:epic"));
            Long cardId = createItemInPublic("ERG card");

            MvcResult result = addDependency(cardId, epicId);
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            JsonNode view = jsonOf(result);
            assertThat(view.get("dependsOn").toString()).contains("\"id\":" + epicId);
            assertThat(view.has("warnings")).isTrue();
            assertThat(view.get("warnings").toString())
                    .contains(WorkItemDependencyService.EPIC_DEPENDENCY)
                    .contains("after:")
                    .contains("WIKI4AI-263");
        }

        @Test
        void edgeOntoParentWithChildrenWarns() throws Exception {
            Long parentId = createItemInPublic("ERG parent");
            Long child = createItemInPublic("ERG child via update");
            assertThat(putItem(child, Map.of("parentId", parentId)).getResponse().getStatus())
                    .isEqualTo(200);

            Long card = createItemInPublic("ERG card on parent");
            JsonNode view = jsonOf(addDependency(card, parentId));
            assertThat(view.get("warnings").toString())
                    .contains(WorkItemDependencyService.EPIC_DEPENDENCY)
                    .contains("child item");
        }

        @Test
        void thirdDependentOnAPlainItemTripsTheThreshold() throws Exception {
            Long target = createItemInPublic("ERG plain hub");
            Long a = createItemInPublic("ERG dep A");
            Long b = createItemInPublic("ERG dep B");
            Long c = createItemInPublic("ERG dep C");

            assertThat(jsonOf(addDependency(a, target)).has("warnings")).isFalse();
            assertThat(jsonOf(addDependency(b, target)).has("warnings")).isFalse();
            JsonNode third = jsonOf(addDependency(c, target));
            assertThat(third.get("warnings").toString())
                    .contains(WorkItemDependencyService.EPIC_DEPENDENCY)
                    .contains("depend on it");
        }

        @Test
        void adminClosesEpicFromReadyInOneCallWithAutoResult() throws Exception {
            Long epicId = createItem("ERG epic to close", publicProjectId, List.of("kind:epic"));
            assertThat(putItem(epicId, Map.of("status", "ready")).getResponse().getStatus())
                    .isEqualTo(200);

            authenticate(ADMIN, adminActorId, List.of("read", "write", "admin"));
            MvcResult closed = putItem(epicId, Map.of("status", "done",
                    "reason", "epik hotovy, vsetky child karty splnene"));
            assertThat(closed.getResponse().getStatus()).isEqualTo(200);
            assertThat(jsonOf(closed).get("status").asText()).isEqualTo("done");

            // the automatic result comment: kind=result, marked admin_close, names the reason
            List<String> resultBodies = workItemCommentRepository
                    .findByWorkItemIdOrderByCreatedAtAscIdAsc(epicId).stream()
                    .filter(c -> WorkItemCommentContract.KIND_RESULT.equals(c.getKind()))
                    .map(c -> c.getBody())
                    .toList();
            assertThat(resultBodies).hasSize(1);
            assertThat(resultBodies.get(0))
                    .contains("erg-admin-agent")
                    .contains("epik hotovy, vsetky child karty splnene");

            // and the dependents unlock: a card waiting on the epic can now go ready+claim
            authenticate(OWNER, ownerActorId);
            Long cardId = createItemInPublic("ERG card waiting on epic");
            assertThat(addDependency(cardId, epicId).getResponse().getStatus()).isEqualTo(200);
            assertThat(putItem(cardId, Map.of("status", "ready")).getResponse().getStatus())
                    .isEqualTo(200);
            mockMvc.perform(post("/api/v1/work-items/" + cardId + "/claim"))
                    .andExpect(status().isOk());
        }

        @Test
        void nonAdminReadyToDoneKeepsIts409() throws Exception {
            Long epicId = createItem("ERG epic for 409", publicProjectId, List.of("kind:epic"));
            assertThat(putItem(epicId, Map.of("status", "ready")).getResponse().getStatus())
                    .isEqualTo(200);

            MvcResult refused = putItem(epicId, Map.of("status", "done", "reason", "skuska"));
            assertThat(refused.getResponse().getStatus()).isEqualTo(409);
            assertThat(refused.getResponse().getContentAsString())
                    .contains("Invalid status transition 'ready' -> 'done'");
            // nothing was written: no result comment, state unchanged
            assertThat(workItemCommentRepository
                    .findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(
                            epicId, WorkItemCommentContract.KIND_RESULT))
                    .isEmpty();
            assertThat(workItemRepository.findById(epicId).orElseThrow().getStatus())
                    .isEqualTo(WorkItem.STATUS_READY);
        }

        @Test
        void adminCloseFromBacklogIsStillRefused() throws Exception {
            Long itemId = createItemInPublic("ERG backlog item");

            authenticate(ADMIN, adminActorId, List.of("read", "write", "admin"));
            MvcResult refused = putItem(itemId, Map.of("status", "done", "reason", "len ready→done"));
            assertThat(refused.getResponse().getStatus()).isEqualTo(409);
        }

        @Test
        void adminCloseKeepsAnExistingResultCommentAndAddsNoSecondOne() throws Exception {
            Long epicId = createItem("ERG epic with result", publicProjectId, List.of("kind:epic"));
            assertThat(putItem(epicId, Map.of("status", "ready")).getResponse().getStatus())
                    .isEqualTo(200);
            postComment(epicId, commentBody("result", "Práca hotová — vlastný result.",
                    Map.of("where", "review", "next", "done", "artifacts", List.of("MR !x"))));

            authenticate(ADMIN, adminActorId, List.of("read", "write", "admin"));
            assertThat(putItem(epicId, Map.of("status", "done", "reason", "hotovo"))
                    .getResponse().getStatus()).isEqualTo(200);

            assertThat(workItemCommentRepository
                    .findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(
                            epicId, WorkItemCommentContract.KIND_RESULT))
                    .as("the item's own result stands; no automatic twin")
                    .hasSize(1);
        }

        @Test
        void adminCloseCarriesTheSecretGuardOnTheReason() throws Exception {
            // WIKI4AI-234 applies to the automatic result comment's reason exactly as
            // to the automatic status comment: a token-shaped reason is refused (422)
            // and the WHOLE close rolls back — a board whose thread contradicts its
            // state is worse than a refused move.
            Long epicId = createItem("ERG epic secret reason", publicProjectId, List.of("kind:epic"));
            assertThat(putItem(epicId, Map.of("status", "ready")).getResponse().getStatus())
                    .isEqualTo(200);

            authenticate(ADMIN, adminActorId, List.of("read", "write", "admin"));
            MvcResult refused = putItem(epicId, Map.of("status", "done",
                    "reason", "heslo je w4a_supersecret_token_hodnota"));
            assertThat(refused.getResponse().getStatus()).isEqualTo(422);
            assertThat(workItemRepository.findById(epicId).orElseThrow().getStatus())
                    .as("the close rolled back — the epic is still ready")
                    .isEqualTo(WorkItem.STATUS_READY);
            assertThat(workItemCommentRepository
                    .findByWorkItemIdAndKindOrderByCreatedAtAscIdAsc(
                            epicId, WorkItemCommentContract.KIND_RESULT))
                    .as("no automatic result comment survived the rollback")
                    .isEmpty();
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 5. GET /api/v1/comments/{id} — the flat read
    // ══════════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("WIKI4AI-263 (5): flat comment read by id alone")
    class FlatCommentRead {

        @Test
        void ownCommentReadsWithoutTheWorkItem() throws Exception {
            Long itemId = createItemInPublic("ERG flat read item");
            long commentId = jsonOf(postComment(itemId, commentBody("note",
                    "Plné body komentára — `backticks` a #citácie vrátane.",
                    Map.of("klic", "hodnota")))).get("id").asLong();

            MvcResult read = mockMvc.perform(get("/api/v1/comments/" + commentId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(commentId))
                    .andExpect(jsonPath("$.workItemId").value(itemId))
                    .andExpect(jsonPath("$.kind").value("note"))
                    .andExpect(jsonPath("$.body").value(
                            "Plné body komentára — `backticks` a #citácie vrátane."))
                    .andReturn();

            // the whole payload, not a summary
            assertThat(jsonOf(read).get("payload").get("klic").asText()).isEqualTo("hodnota");
        }

        @Test
        void flatReadEqualsNestedRead() throws Exception {
            Long itemId = createItemInPublic("ERG flat vs nested");
            long commentId = jsonOf(postComment(itemId, questionBody(
                    "Otázka na porovnanie", "nepokračujem"))).get("id").asLong();

            JsonNode flat = jsonOf(mockMvc.perform(get("/api/v1/comments/" + commentId))
                    .andExpect(status().isOk()).andReturn());
            JsonNode nested = jsonOf(mockMvc.perform(get(
                    "/api/v1/work-items/" + itemId + "/comments/" + commentId))
                    .andExpect(status().isOk()).andReturn());

            assertThat(flat.get("body").asText()).isEqualTo(nested.get("body").asText());
            assertThat(flat.get("payload").toString()).isEqualTo(nested.get("payload").toString());
            assertThat(flat.get("kind").asText()).isEqualTo(nested.get("kind").asText());
        }

        @Test
        void unknownIdIs404() throws Exception {
            MvcResult result = mockMvc.perform(get("/api/v1/comments/999999999"))
                    .andExpect(status().isNotFound())
                    .andReturn();
            assertThat(result.getResponse().getContentAsString())
                    .contains("Comment 999999999 does not exist");
        }

        @Test
        void commentBehindAForeignPrivateProjectIsTheSame404Sentence() throws Exception {
            authenticate(STRANGER, strangerActorId);
            Long privateItem = createItem("ERG private item", strangerPrivateProjectId);
            long commentId = jsonOf(postComment(privateItem, commentBody("note",
                    "Súkromná diskusia cudzieho projektu.", null))).get("id").asLong();

            authenticate(OWNER, ownerActorId);
            MvcResult flat = mockMvc.perform(get("/api/v1/comments/" + commentId))
                    .andExpect(status().isNotFound())
                    .andReturn();
            MvcResult unknown = mockMvc.perform(get("/api/v1/comments/999999998"))
                    .andExpect(status().isNotFound())
                    .andReturn();

            // one sentence for both — only the id differs, so this endpoint is not an
            // id oracle: a hidden comment and a nonexistent one answer identically.
            String hidden = objectMapper.readTree(flat.getResponse().getContentAsString())
                    .get("message").asText();
            String unknownMsg = objectMapper.readTree(unknown.getResponse().getContentAsString())
                    .get("message").asText();
            assertThat(hidden).isEqualTo("Comment " + commentId + " does not exist");
            assertThat(hidden.replaceAll("\\d+", "#")).isEqualTo(unknownMsg.replaceAll("\\d+", "#"));
        }

        @Test
        void commentOnAForeignPublicProjectIs403() throws Exception {
            authenticate(STRANGER, strangerActorId);
            Long strangerItem = createItem("ERG stranger public item", strangerPublicProjectId);
            long commentId = jsonOf(postComment(strangerItem, commentBody("note",
                    "Komentár cudzieho verejného projektu.", null))).get("id").asLong();

            authenticate(OWNER, ownerActorId);
            mockMvc.perform(get("/api/v1/comments/" + commentId))
                    .andExpect(status().isForbidden());
        }

        @Test
        void derivedFieldsRideTheFlatReadToo() throws Exception {
            Long itemId = createItemInPublic("ERG derived fields item");
            long first = jsonOf(postComment(itemId, commentBody("note",
                    "Prvá verzia.", null))).get("id").asLong();
            long second = jsonOf(postComment(itemId, commentBody("note",
                    "Opravená verzia.", Map.of("supersedes_comment_id", first))))
                    .get("id").asLong();

            JsonNode flat = jsonOf(mockMvc.perform(get("/api/v1/comments/" + first))
                    .andExpect(status().isOk()).andReturn());
            assertThat(flat.get("supersededBy").asLong()).isEqualTo(second);
        }
    }
}
