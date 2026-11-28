package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.InboxItemDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ApiToken;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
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

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-269: the ninth inbox stream, {@code question_answered}.
 *
 * <h2>The fact the stream carries</h2>
 * A {@code decision} comment whose payload carries {@code answers_question_id} closes a
 * question — WIKI4AI-263 made that closure visible to {@code project_questions}. This card
 * is about the OTHER end of the link: the author of the question must learn of the answer
 * even when the decision text does not {@code @mention} them and the question sat on a
 * card they do not own. The incident of 2026-11-24: three managers stood 20+ minutes
 * waiting for answers that had already been written, because the comment stream is scoped
 * to items the reader created or holds and the question was escalated precisely because
 * it sat on a foreign card.
 *
 * <h2>The design decisions this class pins</h2>
 * <ul>
 *   <li><b>Derived, no table, no migration</b> — the stream reads
 *   {@code work_item_comments} through the answer-link column V32 added; the write path
 *   already validated the link (decision kind, target a question of the same work item).</li>
 *   <li><b>A cursor position of its own</b> ({@code question_answered:<decision id>}) even
 *   though the id-space is shared with comment/mention/escalation — the escalation
 *   precedent. A shared position would couple streams that scan different row sets:
 *   advancing the comment stream past a decision would hide the answer, and the reverse.
 *   An eight-position cursor written before this stream existed is accepted with the
 *   position at 0 — the stream is late, never lost.</li>
 *   <b>mark-seen never advances it</b>: the marker is an event id, the position is a
 *   comment id — two independent sequences, the {@code vault} rule restated.</li>
 *   <li><b>Dedup with the mention stream</b>: when the decision text {@code @mention}ed
 *   the question's author, the mention stream already carries the full comment and this
 *   stream stays silent — one fact, one item, and the mention item wins because it is
 *   what existed before this card. The same suppression applies when the reader created
 *   or holds the item the decision sits on: the comment stream carries it there.</li>
 *   <li><b>Retract</b>: a retracted decision hides the item (the answer was withdrawn);
 *   a retracted question hides it too (the question was withdrawn, the answer is moot).
 *   Both are the WIKI4AI-217 rule for comment-derived streams, and the question's
 *   retraction is visible to the same hygiene pass because the write-time rule puts
 *   question and decision on the same work item.</li>
 * </ul>
 *
 * <h2>Style</h2>
 * Same harness as {@code ActorInboxVaultStreamIntegrationTest}: real H2, real services,
 * real controllers, authentication in the shape {@code JwtAuthenticationFilter} produces
 * for a {@code w4a_} token, fixtures written through the production write path only,
 * Rule 5b cleaning before AND after every test.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("Inbox question_answered stream (WIKI4AI-269): the answer owed to the question's author")
class ActorInboxQuestionAnsweredStreamIntegrationTest {

    private static final String OWNER = "wi269_owner";
    private static final String ASKER_HANDLE = "wi269-asker";
    private static final String ANSWERER_HANDLE = "wi269-answerer";
    private static final String OUTSIDER_HANDLE = "wi269-outsider";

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
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private Long askerId;
    private Long answererId;
    private Long outsiderId;
    private Long askerTokenId;
    private Long answererTokenId;
    private Long outsiderTokenId;
    private Long publicProjectId;
    /** The card under test — created by the ANSWERER, so the asker does not own it. */
    private Long foreignItemId;

    // ── Rule 5b ───────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() throws Exception {
        SecurityContextHolder.clearContext();
        cleanState();

        Long ownerId = saveUser(OWNER).getId();

        askerId = saveActor(ASKER_HANDLE, ownerId).getId();
        answererId = saveActor(ANSWERER_HANDLE, ownerId).getId();
        outsiderId = saveActor(OUTSIDER_HANDLE, ownerId).getId();

        askerTokenId = saveToken("wi269-asker-token", askerId, ownerId).getId();
        answererTokenId = saveToken("wi269-answerer-token", answererId, ownerId).getId();
        outsiderTokenId = saveToken("wi269-outsider-token", outsiderId, ownerId).getId();

        publicProjectId = projectService.createProject(
                com.wiki4ai.dto.ProjectCreateDTO.builder()
                        .name("WI269 Public").visibility(Project.VISIBILITY_PUBLIC).build(),
                OWNER).getId();
        addProjectActor(publicProjectId, askerId, ProjectActor.ROLE_WORKER);
        addProjectActor(publicProjectId, answererId, ProjectActor.ROLE_WORKER);
        addProjectActor(publicProjectId, outsiderId, ProjectActor.ROLE_WORKER);

        // The foreign card: authored by the answerer, so neither the asker nor the
        // outsider created or holds it — the comment stream of neither would carry the
        // decision, which is the whole premise of the card.
        authenticateAs(answererId, answererTokenId);
        foreignItemId = createItem("WI269 foreign card");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** mentions → comments → events → work_items → project_actors → permissions → tokens → actors → projects → users. */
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
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    private User saveUser(String username) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(com.wiki4ai.model.Role.USER);
        return userRepository.save(user);
    }

    private Actor saveActor(String handle, Long ownerUserId) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setStatus(Actor.STATUS_ACTIVE);
        actor.setOwnerUserId(ownerUserId);
        return actorRepository.save(actor);
    }

    private ApiToken saveToken(String name, Long actorId, Long userId) {
        return apiTokenRepository.save(ApiToken.builder()
                .user(userRepository.findById(userId).orElseThrow())
                .name(name)
                .tokenHash("0".repeat(64))
                .tokenPrefix("wi269tok")
                .actorId(actorId)
                .build());
    }

    private void addProjectActor(Long projectId, Long actorId, String role) {
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId)
                .actorId(actorId)
                .role(role)
                .build());
    }

    /** The SecurityContext shape a {@code w4a_} token produces: principal the human, details the actor. */
    private void authenticateAs(Long actorId, Long tokenId) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                OWNER, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        Long userId = userRepository.findByUsername(OWNER).orElseThrow().getId();
        authentication.setDetails(new ApiTokenAuthenticationDetails(
                tokenId, userId, actorId, List.of("read", "write")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Long createItem(String title) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", publicProjectId);
        body.put("title", title);
        return objectMapper.readTree(mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asLong();
    }

    /** The asker asks on the foreign card — the card's premise. Returns the question comment id. */
    private long askerAsksOnForeignCard(String text) throws Exception {
        authenticateAs(askerId, askerTokenId);
        return postComment(foreignItemId, questionBody(text, "pokračujem defaultom"));
    }

    /** The answerer answers a question with a decision. Returns the decision comment id. */
    private long answererAnswers(long questionId, String what, String bodyText) throws Exception {
        authenticateAs(answererId, answererTokenId);
        return postComment(foreignItemId, decisionBody(what, "review rozhodlo", "WI269",
                bodyText, Map.of("answers_question_id", questionId)));
    }

    private MvcResult postCommentRaw(Long itemId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
    }

    private long postComment(Long itemId, Map<String, Object> body) throws Exception {
        MvcResult result = postCommentRaw(itemId, body);
        assertThat(result.getResponse().getStatus())
                .as("the fixture is written through the production write path and must stick")
                .isEqualTo(201);
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("id").asLong();
    }

    private Map<String, Object> questionBody(String text, String defaultIfNoAnswer) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("blocking", true);
        payload.put("deadline", "2026-12-31T18:00:00Z");
        payload.put("default_if_no_answer", defaultIfNoAnswer);
        return commentBody("question", text, payload);
    }

    private Map<String, Object> decisionBody(String what, String why, String appliesTo,
                                             String bodyText, Map<String, Object> extraPayload) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("what", what);
        payload.put("why", why);
        payload.put("applies_to", appliesTo);
        if (extraPayload != null) {
            payload.putAll(extraPayload);
        }
        return commentBody("decision", bodyText, payload);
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

    // ── Reading the inbox ─────────────────────────────────────────────────────

    private JsonNode readInbox(Long actorId, Long tokenId, String cursor) throws Exception {
        authenticateAs(actorId, tokenId);
        String query = cursor == null ? "" : "?cursor="
                + URLEncoder.encode(cursor, StandardCharsets.UTF_8);
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + actorId + "/inbox" + query))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode askerInbox(String cursor) throws Exception {
        return readInbox(askerId, askerTokenId, cursor);
    }

    private List<JsonNode> ofStream(JsonNode inbox, String stream) {
        List<JsonNode> only = new ArrayList<>();
        inbox.get("items").forEach(node -> {
            if (stream.equals(node.get("stream").asText())) {
                only.add(node);
            }
        });
        return only;
    }

    private String decodedCursor(JsonNode inbox) {
        return new String(Base64.getUrlDecoder().decode(inbox.get("nextCursor").asText()),
                StandardCharsets.UTF_8);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 1. The card's acceptance line: the author of a question on a FOREIGN card
    //    gets the answer in their inbox, with no @mention anywhere.
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("the question's author sees stream=question_answered without any @mention, "
            + "even though the question sat on a card they do not own")
    void answerToForeignQuestionArrivesWithoutMention() throws Exception {
        long questionId = askerAsksOnForeignCard("Mám zlúčiť BE !64 sám?");
        long decisionId = answererAnswers(questionId, "NE — až po review",
                "Uzavieram otázku — rozhodnutie je v payload.");

        JsonNode inbox = askerInbox(null);
        List<JsonNode> answered = ofStream(inbox, InboxItemDTO.STREAM_QUESTION_ANSWERED);
        assertThat(answered).hasSize(1);
        JsonNode item = answered.get(0);

        // The link the card asks for: workItemId + the decision comment id, restated in
        // the payload so one item is enough to act.
        assertThat(item.get("id").asLong()).isEqualTo(decisionId);
        assertThat(item.get("workItemId").asLong()).isEqualTo(foreignItemId);
        assertThat(item.get("kind").asText()).isEqualTo("decision");
        assertThat(item.get("title").asText()).isEqualTo("WI269 foreign card");
        assertThat(item.get("body").asText())
                .as("the short text is the decision's body")
                .isEqualTo("Uzavieram otázku — rozhodnutie je v payload.");
        assertThat(item.get("createdAt").asText()).isNotBlank();

        JsonNode payload = item.get("payload");
        assertThat(payload.get("answers_question_id").asLong()).isEqualTo(questionId);
        assertThat(payload.get("decisionCommentId").asLong()).isEqualTo(decisionId);
        assertThat(payload.get("questionCommentId").asLong()).isEqualTo(questionId);
        assertThat(payload.get("questionBody").asText()).isEqualTo("Mám zlúčiť BE !64 sám?");
        assertThat(payload.get("what").asText()).isEqualTo("NE — až po review");
        assertThat(payload.get("applies_to").asText()).isEqualTo("WI269");

        // No @mention was written, and the asker neither created nor holds the card: the
        // other streams stay silent — this stream is the ONLY thing that carries the fact.
        assertThat(ofStream(inbox, InboxItemDTO.STREAM_MENTION)).isEmpty();
        assertThat(ofStream(inbox, InboxItemDTO.STREAM_COMMENT)).isEmpty();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 2. Dedup with the mention stream: when the decision @mentions the author,
    //    the mention item wins and this stream stays silent.
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("a decision that @mentions the question's author arrives EXACTLY ONCE — "
            + "through the mention stream; question_answered stays silent")
    void decisionMentioningTheAuthorDeliversOnceThroughMention() throws Exception {
        long questionId = askerAsksOnForeignCard("Ktorú variantu použiť?");

        authenticateAs(answererId, answererTokenId);
        long decisionId = postComment(foreignItemId, decisionBody(
                "Varianta B", "review rozhodlo", "WI269",
                "@" + ASKER_HANDLE + " — odpoveď: varianta B, detaily v payload.",
                Map.of("answers_question_id", questionId)));

        JsonNode inbox = askerInbox(null);
        List<JsonNode> mention = ofStream(inbox, InboxItemDTO.STREAM_MENTION);
        assertThat(mention)
                .as("the mention stream carries the full comment — it existed before this card")
                .hasSize(1);
        assertThat(mention.get(0).get("id").asLong()).isEqualTo(decisionId);
        assertThat(ofStream(inbox, InboxItemDTO.STREAM_QUESTION_ANSWERED))
                .as("one fact, one item: the supplement stays silent when the mention delivered")
                .isEmpty();
    }

    @Test
    @DisplayName("the author who OWNS the card gets the decision through the comment stream; "
            + "question_answered stays silent there too")
    void authorOwningTheCardGetsItThroughCommentStreamOnly() throws Exception {
        // The outsider asks on a card the outsider CREATED, and the answerer answers it.
        authenticateAs(outsiderId, outsiderTokenId);
        long ownItem = createItem("WI269 outsider's own card");
        long questionId = postComment(ownItem, questionBody("Mám to zlúčiť?", "nechám na review"));

        authenticateAs(answererId, answererTokenId);
        long decisionId = postComment(ownItem, decisionBody(
                "Áno", "review schválil", "WI269", "Zlúč to.",
                Map.of("answers_question_id", questionId)));

        JsonNode inbox = readInbox(outsiderId, outsiderTokenId, null);
        List<JsonNode> comments = ofStream(inbox, InboxItemDTO.STREAM_COMMENT);
        assertThat(comments.stream().map(n -> n.get("id").asLong()))
                .as("the comment stream of the card's author carries the decision")
                .contains(decisionId);
        assertThat(ofStream(inbox, InboxItemDTO.STREAM_QUESTION_ANSWERED))
                .as("the same suppression as the mention rule: the reader already receives"
                        + " the comment through the stream scoped to their own items")
                .isEmpty();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 3. A foreign actor — one who asked nothing — sees nothing.
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("an actor who did not ask the question gets no question_answered item")
    void foreignActorSeesNothing() throws Exception {
        long questionId = askerAsksOnForeignCard("Cudzí problém?");
        answererAnswers(questionId, "Nie", "odpoveď");

        JsonNode outsiderInbox = readInbox(outsiderId, outsiderTokenId, null);
        assertThat(ofStream(outsiderInbox, InboxItemDTO.STREAM_QUESTION_ANSWERED)).isEmpty();
        assertThat(ofStream(outsiderInbox, InboxItemDTO.STREAM_MENTION)).isEmpty();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 4. A decision WITHOUT the answer link is just a decision.
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("a decision without answers_question_id produces no question_answered item"
            + " for anybody")
    void decisionWithoutAnswerLinkProducesNothing() throws Exception {
        askerAsksOnForeignCard("Odpovedz mi, prosím.");

        authenticateAs(answererId, answererTokenId);
        postComment(foreignItemId, decisionBody(
                "Rozhodnutie bez väzby", "bez väzby na otázku", "WI269",
                "Toto je decision, ale neuzatvára žiadnu otázku.", null));

        assertThat(ofStream(askerInbox(null), InboxItemDTO.STREAM_QUESTION_ANSWERED)).isEmpty();
        assertThat(ofStream(readInbox(outsiderId, outsiderTokenId, null),
                InboxItemDTO.STREAM_QUESTION_ANSWERED)).isEmpty();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 5. Each author gets THEIR answer: the stream is keyed by the question's
    //    author, not by the card and not by the decision's author.
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("two questions by two authors on one card: each author receives exactly"
            + " the decision that closed THEIR question")
    void eachAuthorGetsTheirOwnAnswer() throws Exception {
        long askerQuestion = askerAsksOnForeignCard("Otázka od askera");

        authenticateAs(outsiderId, outsiderTokenId);
        long outsiderQuestion = postComment(foreignItemId,
                questionBody("Otázka od outsidera", "default outsidera"));

        long answerToAsker = answererAnswers(askerQuestion, "Odpoveď pre askera", "A");
        long answerToOutsider = answererAnswers(outsiderQuestion, "Odpoveď pre outsidera", "B");

        List<JsonNode> forAsker = ofStream(askerInbox(null), InboxItemDTO.STREAM_QUESTION_ANSWERED);
        assertThat(forAsker).hasSize(1);
        assertThat(forAsker.get(0).get("id").asLong()).isEqualTo(answerToAsker);
        assertThat(forAsker.get(0).get("payload").get("questionCommentId").asLong())
                .isEqualTo(askerQuestion);

        List<JsonNode> forOutsider =
                ofStream(readInbox(outsiderId, outsiderTokenId, null),
                        InboxItemDTO.STREAM_QUESTION_ANSWERED);
        assertThat(forOutsider).hasSize(1);
        assertThat(forOutsider.get(0).get("id").asLong()).isEqualTo(answerToOutsider);
        assertThat(forOutsider.get(0).get("payload").get("questionCommentId").asLong())
                .isEqualTo(outsiderQuestion);
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 6. The cursor: an eight-position cursor written before this stream existed
    //    is accepted (position 0, the stream is read from its start), the new
    //    cursor carries the ninth position, and the stream merges chronologically.
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("an eight-position legacy cursor is accepted and reads the stream from its"
            + " start; the new cursor carries question_answered; the merge is chronological")
    void legacyCursorStillWorksAndMergeIsChronological() throws Exception {
        // The asker's OWN card with a note — so the page carries a comment-stream item
        // too, and the chronological merge can be asserted across the two streams.
        authenticateAs(askerId, askerTokenId);
        long ownItem = createItem("WI269 asker's own card");
        long noteId = postComment(ownItem, commentBody("note", "poznámka pred odpoveďou", null));

        long questionId = askerAsksOnForeignCard("Kedy?");
        long decisionId = answererAnswers(questionId, "Hneď", "odpoveď");

        // (a) A cursor written BEFORE this stream existed — eight positions — is accepted
        // and the stream is read from its start: "the upgrade is late", not a bug.
        String legacyCursor = Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("item:0,comment:0,mention:0,released:0,events:0,escalation:0,"
                        + "window_closing:0,vault:0")
                        .getBytes(StandardCharsets.UTF_8));
        JsonNode legacyPage = askerInbox(legacyCursor);
        List<JsonNode> answered = ofStream(legacyPage, InboxItemDTO.STREAM_QUESTION_ANSWERED);
        assertThat(answered)
                .as("an eight-position cursor still sees the ninth stream")
                .hasSize(1);
        assertThat(answered.get(0).get("id").asLong()).isEqualTo(decisionId);

        // (b) The page merges chronologically: the note (earlier) before the answer (later).
        List<String> order = new ArrayList<>();
        legacyPage.get("items").forEach(node -> {
            String stream = node.get("stream").asText();
            if (InboxItemDTO.STREAM_COMMENT.equals(stream)
                    || InboxItemDTO.STREAM_QUESTION_ANSWERED.equals(stream)) {
                order.add(stream + ":" + node.get("id").asLong());
            }
        });
        assertThat(order)
                .as("createdAt orders the merged page: the note was written before the answer")
                .containsExactly("comment:" + noteId, "question_answered:" + decisionId);

        // (c) The new cursor carries the ninth position, and polling WITH it retires the
        // answer — the cursor is the only thing that advances this stream.
        String cursor = legacyPage.get("nextCursor").asText();
        assertThat(decodedCursor(legacyPage))
                .as("the emitted cursor carries the question_answered position")
                .contains("question_answered:" + decisionId);
        assertThat(ofStream(askerInbox(cursor), InboxItemDTO.STREAM_QUESTION_ANSWERED))
                .as("polling with the returned cursor does not re-announce the answer")
                .isEmpty();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 7. mark-seen never moves the question_answered position — the marker is an
    //    event id, the position is a comment id (the vault rule restated).
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("mark-seen by event id and mark-seen before=cursor both leave the "
            + "question_answered item in the inbox; only the cursor retires it")
    void markSeenNeverMovesTheQuestionAnsweredPosition() throws Exception {
        // The asker holds an item, so their event stream has a real newest event id —
        // mark-seen has something to move, and must still not move this position.
        authenticateAs(askerId, askerTokenId);
        long heldItem = createItem("WI269 asker held item");
        mockMvc.perform(put("/api/v1/work-items/" + heldItem)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ready\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/work-items/" + heldItem + "/claim"))
                .andExpect(status().isOk());

        long questionId = askerAsksOnForeignCard("Počká mi mark-seen túto odpoveď?");
        long decisionId = answererAnswers(questionId, "Nie", "mark-seen moved marker, not cursor");

        // (a) mark-seen with an event id — and even with THIS decision's comment id, a
        // number from a different sequence — must not acknowledge the answer.
        authenticateAs(askerId, askerTokenId);
        mockMvc.perform(post("/api/v1/actors/" + askerId + "/inbox/mark-seen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventId\":" + decisionId + "}"))
                .andExpect(status().isNoContent());
        assertThat(ofStream(askerInbox(null), InboxItemDTO.STREAM_QUESTION_ANSWERED))
                .as("mark-seen(event id) moved the marker, not the question_answered position")
                .hasSize(1);

        // (b) mark-seen with before=cursor moves the marker to the cursor's event
        // positions — and still does not move this position.
        JsonNode first = askerInbox(null);
        String cursor = first.get("nextCursor").asText();
        authenticateAs(askerId, askerTokenId);
        mockMvc.perform(post("/api/v1/actors/" + askerId + "/inbox/mark-seen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"before\":\"" + cursor + "\"}"))
                .andExpect(status().isNoContent());
        assertThat(ofStream(askerInbox(null), InboxItemDTO.STREAM_QUESTION_ANSWERED))
                .as("before=cursor acknowledges events, never comment ids")
                .hasSize(1);

        // (c) Only the cursor moves the position: polling WITH the cursor retires it.
        assertThat(decodedCursor(first)).contains("question_answered:" + decisionId);
        assertThat(ofStream(askerInbox(cursor), InboxItemDTO.STREAM_QUESTION_ANSWERED))
                .as("the cursor is the only thing that advances this stream")
                .isEmpty();
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 8. Retract: a withdrawn answer or a withdrawn question hides the item —
    //    the WIKI4AI-217 rule for comment-derived streams, both directions.
    // ══════════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("a RETRACTED decision hides the question_answered item — the answer was "
            + "withdrawn")
    void retractedDecisionHidesTheAnswer() throws Exception {
        long questionId = askerAsksOnForeignCard("Odpoveď, ktorú autor stiahol?");
        long decisionId = answererAnswers(questionId, "Stiahnutá odpoveď", "táto odpoveď neplatí");

        // The decision's author retracts it (the door appends a retraction note naming it).
        authenticateAs(answererId, answererTokenId);
        mockMvc.perform(post("/api/v1/work-items/" + foreignItemId + "/comments/"
                        + decisionId + "/retract")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"povedal som to omylom, platí iné\"}"))
                .andExpect(status().isOk());

        assertThat(ofStream(askerInbox(null), InboxItemDTO.STREAM_QUESTION_ANSWERED))
                .as("a withdrawn answer is not a fact the author is owed")
                .isEmpty();
    }

    @Test
    @DisplayName("a RETRACTED question hides the question_answered item — the question was "
            + "withdrawn, the answer is moot")
    void retractedQuestionHidesTheAnswer() throws Exception {
        long questionId = askerAsksOnForeignCard("Otázka, ktorú som stiahol sám");
        answererAnswers(questionId, "Odpoveď na stiahnutú otázku", "už neplatí");

        // The question's author retracts the question itself.
        authenticateAs(askerId, askerTokenId);
        mockMvc.perform(post("/api/v1/work-items/" + foreignItemId + "/comments/"
                        + questionId + "/retract")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"otázka znela zle, odpovedať sa nedá\"}"))
                .andExpect(status().isOk());

        assertThat(ofStream(askerInbox(null), InboxItemDTO.STREAM_QUESTION_ANSWERED))
                .as("an answer to a withdrawn question is moot — the stream hides it")
                .isEmpty();
    }
}
