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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-233: notifikačné kanály s politikou — akceptácia karty na H2, reálna
 * servisa, reálny controller, reálny SecretGuardService a reálny inbox.
 *
 * <h2>Tvrdenia, ktoré karta vyžaduje</h2>
 * <ul>
 *   <li><b>adresať je určený a čitateľný</b> — GET kanály aj politiky vracajú
 *   rolu, typ a adresu; otázka smeruje directorovi a odpoveď to hovorí.</li>
 *   <li><b>otázka sa nikdy nedostane k ownerovi</b> — politika question→director:
 *   v outboxu je práve jeden riadok a jeho cieľ je adresa directora, nikdy ownerova.</li>
 *   <li><b>kedy sa neposielá — vzor 239</b> — dve vyhodnotenia tej istej epizódy
 *   (dedupKey) = jeden riadok, druhá odpoveď je {@code suppressed}.</li>
 *   <li><b>neadresovateľný kanál = explicitná chyba</b> — bez politiky aj bez
 *   kanála role je 409 s dôvodom, nie tiché preskočenie; neadresovateľná adresa
 *   je 400 už pri konfigurácii.</li>
 *   <li><b>žiadna tajná hodnota v odpovedi</b> — 422 od SecretGuardu nesie len
 *   druh a pozíciu; umelá hodnota sa v tele odpovedi objavúť nesmie.</li>
 *   <li><b>kanál nemení inbox ani komentáre</b> — GET komentárov je pred notify a
 *   po notify byte-identický, inbox herca sa nepohol (regresia D-85).</li>
 * </ul>
 *
 * <p>Hodnoty sú umelé ({@code smoke-}); test asertuje ich absenciu v chybových
 * odpovediach, nie prítomnosť tajomstiev — tajomstvá tu nie sú vôbec.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-233: kanály, politiky, tlmenie a explicitné chyby")
class NotificationChannelsIntegrationTest {

    private static final String OWNER_USER = "w233_owner_user";
    private static final String FAKE_SECRET = "w4a_smokeNOTAREALSECRET0123456789abcdef";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private WorkItemCommentRepository workItemCommentRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private ApiTokenRepository apiTokenRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ProjectService projectService;
    @Autowired private JdbcTemplate jdbcTemplate;

    private Long directorActorId;
    private Long projectId;
    private String slug;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER_USER, Role.USER);
        directorActorId = saveActor("w233-director", OWNER_USER, Actor.KIND_HUMAN).getId();
        ProjectDTOHolder holder = createProject();
        projectId = holder.id;
        slug = holder.slug;
        addProjectActor(projectId, directorActorId, ProjectActor.ROLE_WORKER);
        authenticate(OWNER_USER, null);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    private record ProjectDTOHolder(Long id, String slug) {
    }

    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM notifications");
        jdbcTemplate.execute("DELETE FROM notification_policies");
        jdbcTemplate.execute("DELETE FROM notification_channels");
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        userRepository.findByUsername(OWNER_USER).ifPresent(userRepository::delete);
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

    private Actor saveActor(String handle, String ownerUsername, String kind) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(kind);
        actor.setStatus(Actor.STATUS_ACTIVE);
        actor.setOwnerUserId(userRepository.findByUsername(ownerUsername).orElseThrow().getId());
        return actorRepository.save(actor);
    }

    private void addProjectActor(Long projectId, Long actorId, String role) {
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId).actorId(actorId).role(role).build());
    }

    private void authenticate(String username, Long actorId) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L,
                userRepository.findByUsername(username).orElseThrow().getId(), actorId,
                List.of("read", "write")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private ProjectDTOHolder createProject() {
        com.wiki4ai.dto.ProjectDTO p = projectService.createProject(
                ProjectCreateDTO.builder().name("W233 Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), OWNER_USER);
        return new ProjectDTOHolder(p.getId(), p.getSlug());
    }

    private JsonNode postJson(String path, Map<String, Object> body) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1" + path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andReturn();
        assertThat(r.getResponse().getStatus())
                .as("POST %s body=%s", path, body)
                .isBetween(200, 299);
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private void setChannel(String role, String type, String target) throws Exception {
        postJson("/projects/" + slug + "/notification-channels",
                Map.of("role", role, "channelType", type, "target", target));
    }

    private void setPolicy(String eventType, String role) throws Exception {
        postJson("/projects/" + slug + "/notification-policies",
                Map.of("eventType", eventType, "role", role));
    }

    private JsonNode notifyPost(String kind, String text, String dedupKey) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", kind);
        body.put("text", text);
        if (dedupKey != null) {
            body.put("dedupKey", dedupKey);
        }
        return postJson("/projects/" + slug + "/notifications", body);
    }

    private JsonNode getJson(String path) throws Exception {
        MvcResult r = mockMvc.perform(get("/api/v1" + path)).andReturn();
        assertThat(r.getResponse().getStatus()).as("GET %s", path).isBetween(200, 299);
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    // ── Akceptácia ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("adresať je určený a čitateľný: kanály aj politiky idú prečítať GETom")
    void addresseeIsDeclaredAndReadable() throws Exception {
        setChannel("owner", "telegram", "@smoke_owner");
        setChannel("director", "email", "smoke-director@example.com");
        setPolicy("question", "director");
        setPolicy("milestone", "owner");

        JsonNode channels = getJson("/projects/" + slug + "/notification-channels");
        assertThat(channels).hasSize(2);
        assertThat(channels.get(0).get("role").asText()).isEqualTo("director");
        assertThat(channels.get(0).get("target").asText()).isEqualTo("smoke-director@example.com");
        assertThat(channels.get(0).get("createdAtUtc").asText()).endsWith("Z");

        JsonNode policies = getJson("/projects/" + slug + "/notification-policies");
        assertThat(policies).hasSize(2);
        assertThat(policies.get(0).get("eventType").asText()).isEqualTo("milestone");
        assertThat(policies.get(0).get("role").asText()).isEqualTo("owner");
    }

    @Test
    @DisplayName("výmena kanála bez zmeny agentov: Upsert na rolí nahradí telegram e-mailom")
    void channelSwapIsOneUpsertOnTheSameRole() throws Exception {
        setChannel("director", "telegram", "@smoke_director");
        setPolicy("question", "director");
        setChannel("director", "email", "smoke-director@example.com");

        JsonNode channels = getJson("/projects/" + slug + "/notification-channels");
        assertThat(channels).as("one channel per role — swap replaces, never doubles")
                .hasSize(1);
        assertThat(channels.get(0).get("channelType").asText()).isEqualTo("email");

        JsonNode result = notifyPost("question", "smoke: may I deploy the module?", null);
        assertThat(result.get("channelType").asText()).isEqualTo("email");
        assertThat(result.get("target").asText()).isEqualTo("smoke-director@example.com");
    }

    @Test
    @DisplayName("otázka smerujúca directorovi sa nikdy nedostane ownerovi")
    void questionNeverReachesOwnerWhenPolicySaysDirector() throws Exception {
        setChannel("owner", "telegram", "@smoke_owner");
        setChannel("director", "email", "smoke-director@example.com");
        setPolicy("question", "director");

        JsonNode result = notifyPost("question", "smoke: which category is reserved here?", null);
        assertThat(result.get("role").asText()).isEqualTo("director");

        JsonNode outbox = getJson("/projects/" + slug + "/notifications");
        assertThat(outbox).hasSize(1);
        assertThat(outbox.get(0).get("target").asText())
                .as("the owner's address must never receive the routed question")
                .isEqualTo("smoke-director@example.com");
        assertThat(outbox.get(0).get("status").asText()).isEqualTo("pending");
    }

    @Test
    @DisplayName("dvojité vyhodnotenie tej istej epizódy = jeden kanál, nie dva (vzor 239)")
    void sameEpisodeIsNotifiedOnce() throws Exception {
        setChannel("owner", "telegram", "@smoke_owner");
        setPolicy("milestone", "owner");

        JsonNode first = notifyPost("milestone", "smoke: F14 shipped", "episode-f14");
        JsonNode second = notifyPost("milestone", "smoke: F14 shipped", "episode-f14");

        assertThat(first.get("status").asText()).isEqualTo("created");
        assertThat(second.get("status").asText()).isEqualTo("suppressed");
        assertThat(second.get("notificationId").asLong())
                .isEqualTo(first.get("notificationId").asLong());
        assertThat(getJson("/projects/" + slug + "/notifications")).hasSize(1);

        // nová epizóda = nový kľúč = nový riadok (tlmenie nie je umlčanie navždy)
        JsonNode third = notifyPost("milestone", "smoke: F15 shipped", "episode-f15");
        assertThat(third.get("status").asText()).isEqualTo("created");
        assertThat(getJson("/projects/" + slug + "/notifications")).hasSize(2);
    }

    @Test
    @DisplayName("neadresovateľné: bez politiky / bez kanála role = 409 s dôvodom, nie tiché preskočenie")
    void unaddressableIsAnExplicitError() throws Exception {
        // žiadna politika pre 'incident'
        mockMvc.perform(post("/api/v1/projects/" + slug + "/notifications")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("kind", "incident", "text", "smoke: disk is full"))))
                .andExpect(status().isConflict());

        // politika existuje, kanál role nie
        setPolicy("incident", "owner");
        mockMvc.perform(post("/api/v1/projects/" + slug + "/notifications")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("kind", "incident", "text", "smoke: disk is full"))))
                .andExpect(status().isConflict());

        // vypnutý kanál tiež nie je tiché preskočenie
        postJson("/projects/" + slug + "/notification-channels",
                Map.of("role", "owner", "channelType", "telegram",
                        "target", "@smoke_owner", "enabled", false));
        mockMvc.perform(post("/api/v1/projects/" + slug + "/notifications")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("kind", "incident", "text", "smoke: disk is full"))))
                .andExpect(status().isConflict());
        assertThat(getJson("/projects/" + slug + "/notifications"))
                .as("a refused notify writes nothing to the outbox").isEmpty();
    }

    @Test
    @DisplayName("neadresovateľná adresa = 400 už pri konfigurácii kanála")
    void undeliverableTargetIsRejectedAtConfigTime() throws Exception {
        mockMvc.perform(post("/api/v1/projects/" + slug + "/notification-channels")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "role", "director", "channelType", "email",
                                "target", "smoke-not-an-address"))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("text s tajomstvom = 422; odpoved nesmie obsahovať umelej hodnoty (WIKI4AI-234)")
    void secretInTextIsRejectedAndNeverEchoed() throws Exception {
        setChannel("owner", "telegram", "@smoke_owner");
        setPolicy("blocker", "owner");

        MvcResult r = mockMvc.perform(post("/api/v1/projects/" + slug + "/notifications")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "kind", "blocker",
                                "text", "smoke: stuck, here is my token " + FAKE_SECRET))))
                .andExpect(status().isUnprocessableEntity())
                .andReturn();
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body)
                .as("the 422 body must name kind+position only, never the value")
                .doesNotContain(FAKE_SECRET);
        assertThat(getJson("/projects/" + slug + "/notifications"))
                .as("a rejected notify stores nothing").isEmpty();
    }

    @Test
    @DisplayName("kanál nemení inbox ani komentáre: GET komentárov byte-identický pred/po notify")
    void notificationsDoNotTouchCommentsOrInbox() throws Exception {
        Map<String, Object> itemBody = new HashMap<>();
        itemBody.put("projectId", projectId);
        itemBody.put("title", "W233 item");
        Long itemId = postJson("/work-items", itemBody).get("id").asLong();
        postJson("/work-items/" + itemId + "/comments",
                Map.of("kind", "note", "body", "smoke: a plain note"));

        String commentsBefore = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String inboxBefore = mockMvc.perform(get("/api/v1/actors/" + directorActorId + "/inbox"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        setChannel("director", "telegram", "@smoke_director");
        setPolicy("review", "director");
        notifyPost("review", "smoke: F14 is ready for review", "episode-f14-review");

        String commentsAfter = mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String inboxAfter = mockMvc.perform(get("/api/v1/actors/" + directorActorId + "/inbox"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(commentsAfter).as("comments GET stays byte-identical (D-85)")
                .isEqualTo(commentsBefore);
        assertThat(inboxAfter).as("inbox is untouched — the channel lives above it, not inside it")
                .isEqualTo(inboxBefore);
    }

    @Test
    @DisplayName("odosielateľ potvrzuje 'sent'; outbox defaultne ukazuje len pending")
    void senderAckMovesRowToSent() throws Exception {
        setChannel("owner", "webhook", "https://smoke.invalid/hook");
        setPolicy("incident", "owner");
        long id = notifyPost("incident", "smoke: queue stalled", null).get("notificationId").asLong();

        mockMvc.perform(post("/api/v1/projects/" + slug + "/notifications/" + id + "/sent"))
                .andExpect(status().isOk());
        assertThat(getJson("/projects/" + slug + "/notifications"))
                .as("default state=pending no longer lists the acked row").isEmpty();
        JsonNode sent = getJson("/projects/" + slug + "/notifications?state=sent");
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).get("sentAtUtc").asText()).endsWith("Z");

        // idempotentné potvrdenie: druhý raz nemení nič
        mockMvc.perform(post("/api/v1/projects/" + slug + "/notifications/" + id + "/sent"))
                .andExpect(status().isOk());
        assertThat(getJson("/projects/" + slug + "/notifications?state=sent")).hasSize(1);
    }
}
