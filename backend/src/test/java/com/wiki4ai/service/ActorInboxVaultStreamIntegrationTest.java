package com.wiki4ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.config.JwtAuthenticationFilter.ApiTokenAuthenticationDetails;
import com.wiki4ai.dto.InboxItemDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ApiToken;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.VaultEntry;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ApiTokenRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.VaultEntryRepository;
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
 * WIKI4AI-151: the eighth inbox stream, {@code vault} — an agent read of a sensitive
 * vault entry is announced to the owner's other agents, not only logged.
 *
 * <h2>What the card decided (c1595) and what these tests pin</h2>
 * The stream is a projection of {@code vault_read_audit} (V50): no new table, no new
 * write path, no migration. An item exists for a row that is
 * <b>granted</b>, <b>sensitive</b>, names a <b>single entry</b>, belongs to the vault of
 * the reader's <b>owner</b>, and was <b>not the reader's own read</b>. The cursor position
 * is a {@code vault_read_audit} id — a different id-space from {@code work_item_events},
 * which is why the seen-marker (an event id) never advances the stream and only the
 * cursor does. Repeated reads of one (actor, entry) pair inside one page collapse into
 * one item; a read after the cursor passed is a new episode.
 *
 * <h2>The fixtures are the production write path</h2>
 * The audit rows are not inserted by hand: every row these tests read was written by
 * {@code VaultReadAuditService} through {@code VaultController}, called through MockMvc
 * with an {@code ApiTokenAuthenticationDetails} on the SecurityContext — the same details
 * the real filter installs for a {@code w4a_} token. The granted/denied split, the
 * per-entry rows of a collection read, the null-entry row of an empty list and the
 * null-actor row of an unbound token are all produced the way production produces them.
 * (Filters are off only because the inbox tests authenticate by hand — the vault
 * controller's own scope check runs inside the controller and is what writes
 * {@code granted=false}, so the denial path is exercised for real.)
 *
 * <h2>Rule 5b</h2>
 * Row-level cleanup in {@code @BeforeEach} AND {@code @AfterEach}, children before
 * parents; the H2 "testdb" is shared across the JVM, so no {@code @DirtiesContext} and
 * names unique to this class.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-151: inbox stream vault — agent reads of sensitive entries")
class ActorInboxVaultStreamIntegrationTest {

    private static final String OWNER = "wi151v_owner";
    private static final String OTHER = "wi151v_other";
    private static final String READER_HANDLE = "wi151v-reader";
    private static final String PEER_HANDLE = "wi151v-peer";
    private static final String FOREIGN_HANDLE = "wi151v-foreign";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private VaultEntryRepository vaultEntryRepository;

    @Autowired
    private ApiTokenRepository apiTokenRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectActorRepository projectActorRepository;

    @Autowired
    private ProjectPermissionRepository projectPermissionRepository;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long ownerId;
    private Long otherId;
    private Long readerId;
    private Long peerId;
    private Long foreignId;
    private Long peerTokenId;
    private Long unboundTokenId;
    private Long sensitiveEntryId;
    private Long plainEntryId;
    private Long otherEntryId;
    private Long publicProjectId;

    // ── Rule 5b ───────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        ownerId = saveUser(OWNER).getId();
        otherId = saveUser(OTHER).getId();

        readerId = saveActor(READER_HANDLE, ownerId).getId();
        peerId = saveActor(PEER_HANDLE, ownerId).getId();
        foreignId = saveActor(FOREIGN_HANDLE, otherId).getId();

        peerTokenId = saveToken("wi151v-peer-token", peerId, ownerId).getId();
        unboundTokenId = saveToken("wi151v-unbound-token", null, ownerId).getId();

        sensitiveEntryId = saveEntry(ownerId, "wi151v SSH host password", "/wi151v", true).getId();
        plainEntryId = saveEntry(ownerId, "wi151v public note", "/wi151v", false).getId();
        otherEntryId = saveEntry(otherId, "wi151v other owner secret", "/wi151v-other", true).getId();

        publicProjectId = projectService.createProject(
                com.wiki4ai.dto.ProjectCreateDTO.builder()
                        .name("WI151V Public").visibility(Project.VISIBILITY_PUBLIC).build(),
                OWNER).getId();
        addProjectActor(publicProjectId, readerId, ProjectActor.ROLE_WORKER);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** vault_read_audit → vault_entries → work_item_comments → work_item_events → work_items → project_actors → project_permissions → api_tokens → actors → projects → users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM vault_read_audit");
        vaultEntryRepository.deleteAll();
        // Comments and events go by native DELETE: their repositories refuse deleteAll(),
        // the same arrangement as every other inbox test class.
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

    private User saveUser(String username) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(Role.USER);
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

    /**
     * A real {@code api_tokens} row: {@code vault_read_audit.token_id} carries an FK, so
     * the details this test installs must name a token that exists — the same row shape a
     * minted {@code w4a_} token has.
     */
    private ApiToken saveToken(String name, Long actorId, Long userId) {
        return apiTokenRepository.save(ApiToken.builder()
                .user(userRepository.findById(userId).orElseThrow())
                .name(name)
                .tokenHash("0".repeat(64))
                .tokenPrefix("wi151tok")
                .actorId(actorId)
                .build());
    }

    private VaultEntry saveEntry(Long userId, String title, String groupPath, boolean sensitive) {
        VaultEntry entry = VaultEntry.builder()
                .userId(userId)
                .title(title)
                .passwordEncrypted("fake-ciphertext-bytes".getBytes(StandardCharsets.UTF_8))
                .iv(new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12})
                .groupPath(groupPath)
                .sensitive(sensitive)
                .build();
        return vaultEntryRepository.save(entry);
    }

    private void addProjectActor(Long projectId, Long actorId, String role) {
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId)
                .actorId(actorId)
                .role(role)
                .build());
    }

    /**
     * Install the SecurityContext the way the filter would for a {@code w4a_} token:
     * the principal is the human who owns the token, the details name the token, the
     * actor it acts as, and its scopes — which is exactly what {@code VaultController}
     * reads to decide granted vs. denied and what to write into the audit.
     */
    private void authenticate(String username, Long actorId, Long tokenId, List<String> scopes) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        Long userId = OWNER.equals(username) ? ownerId : otherId;
        authentication.setDetails(new ApiTokenAuthenticationDetails(tokenId, userId, actorId, scopes));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    // ── The production write path: real vault reads through the controller ────

    /** A granted detail read by the peer agent (its token names the entry). */
    private void peerReadsDetail(Long entryId) throws Exception {
        authenticate(OWNER, peerId, peerTokenId, List.of(VaultScopes.VAULT_READ_PREFIX + entryId));
        mockMvc.perform(get("/api/v1/vault/entries/" + entryId))
                .andExpect(status().isOk());
    }

    /** A detail read by the peer agent whose token does NOT name the entry: 403, audited as denied. */
    private void peerProbesDetailDenied(Long entryId) throws Exception {
        authenticate(OWNER, peerId, peerTokenId, List.of("read"));
        mockMvc.perform(get("/api/v1/vault/entries/" + entryId))
                .andExpect(status().isForbidden());
    }

    /** A collection read whose grant covers nothing: one audit row with a null entry id. */
    private void peerListsNothing(Long entryId) throws Exception {
        authenticate(OWNER, peerId, peerTokenId, List.of(VaultScopes.VAULT_GROUP_PREFIX + "/wi151v-none"));
        mockMvc.perform(get("/api/v1/vault/entries"))
                .andExpect(status().isOk());
    }

    /** A collection read whose group grant serves the entries: one row per served entry. */
    private void peerListsGroup(String groupPath) throws Exception {
        authenticate(OWNER, peerId, peerTokenId, List.of(VaultScopes.VAULT_GROUP_PREFIX + groupPath));
        mockMvc.perform(get("/api/v1/vault/entries"))
                .andExpect(status().isOk());
    }

    // ── Reading the inbox as the reader agent ─────────────────────────────────

    private void authenticateReader() {
        authenticate(OWNER, readerId, peerTokenId, List.of("read"));
    }

    private JsonNode readInbox(String cursor) throws Exception {
        authenticateReader();
        String query = cursor == null ? "" : "?cursor="
                + java.net.URLEncoder.encode(cursor, StandardCharsets.UTF_8);
        MvcResult result = mockMvc.perform(get("/api/v1/actors/" + readerId + "/inbox" + query))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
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

    /** The newest {@code vault_read_audit} id — the id-space of this stream. */
    private long newestAuditId() {
        Long id = jdbcTemplate.queryForObject("SELECT MAX(id) FROM vault_read_audit", Long.class);
        return id == null ? 0L : id;
    }

    private int auditRowCount(String where) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM vault_read_audit WHERE " + where, Integer.class);
        return n == null ? 0 : n;
    }

    // ── Scenario 1: the card's acceptance line ────────────────────────────────

    @Test
    @DisplayName("a granted sensitive read by ANOTHER agent of the same owner appears "
            + "in the reader's inbox, with no secret material")
    void grantedSensitiveReadByPeerAppearsInReaderInbox() throws Exception {
        peerReadsDetail(sensitiveEntryId);

        JsonNode inbox = readInbox(null);
        List<JsonNode> vault = ofStream(inbox, InboxItemDTO.STREAM_VAULT);
        assertThat(vault).hasSize(1);
        JsonNode item = vault.get(0);

        assertThat(item.get("id").asLong()).isEqualTo(newestAuditId());
        assertThat(item.get("kind").asText()).isEqualTo("detail");
        assertThat(item.has("workItemId")).isFalse();
        assertThat(item.get("createdAt").asText()).isNotBlank();

        JsonNode payload = item.get("payload");
        assertThat(payload.get("entryId").asLong()).isEqualTo(sensitiveEntryId);
        assertThat(payload.get("operation").asText()).isEqualTo("detail");
        assertThat(payload.get("sensitive").asBoolean()).isTrue();
        assertThat(payload.get("subjectActorId").asLong()).isEqualTo(peerId);
        assertThat(payload.get("subjectActorHandle").asText()).isEqualTo(PEER_HANDLE);

        // No secret material — not even the entry's title.
        String body = item.get("body").asText();
        assertThat(body).contains(PEER_HANDLE).contains("entry " + sensitiveEntryId);
        assertThat(body).doesNotContain("SSH host password");
        assertThat(payload.toString()).doesNotContain("SSH host password");
    }

    // ── Scenario 2: the filter's sensitive clause ─────────────────────────────

    @Test
    @DisplayName("a granted read of a NON-sensitive entry is audited but never announced")
    void nonSensitiveReadIsNotAnnounced() throws Exception {
        peerReadsDetail(plainEntryId);

        assertThat(auditRowCount("granted = true AND entry_id = " + plainEntryId)).isEqualTo(1);
        assertThat(ofStream(readInbox(null), InboxItemDTO.STREAM_VAULT)).isEmpty();
    }

    // ── Scenario 3: the filter's granted clause ───────────────────────────────

    @Test
    @DisplayName("a DENIED probe is logged for forensics and is not an event to announce")
    void deniedProbeIsLoggedButNotAnnounced() throws Exception {
        peerProbesDetailDenied(sensitiveEntryId);

        assertThat(auditRowCount("granted = false AND entry_id = " + sensitiveEntryId)).isEqualTo(1);
        assertThat(ofStream(readInbox(null), InboxItemDTO.STREAM_VAULT)).isEmpty();
    }

    // ── Scenario 4: dedup per (actor, entry) and the new episode after the cursor ──

    @Test
    @DisplayName("three reads of one (agent, entry) inside one page collapse into ONE item; "
            + "a read after the cursor passed is a NEW episode")
    void repeatedReadsCollapseAndANewEpisodeStartsAfterTheCursor() throws Exception {
        peerReadsDetail(sensitiveEntryId);
        peerReadsDetail(sensitiveEntryId);
        peerReadsDetail(sensitiveEntryId);
        assertThat(auditRowCount("entry_id = " + sensitiveEntryId)).isEqualTo(3);

        JsonNode first = readInbox(null);
        List<JsonNode> vault = ofStream(first, InboxItemDTO.STREAM_VAULT);
        assertThat(vault).as("one episode, not three keystrokes").hasSize(1);
        // The representative is the LAST row of the pair: the item is stamped when the
        // read last happened.
        assertThat(vault.get(0).get("id").asLong()).isEqualTo(newestAuditId());

        String cursor = first.get("nextCursor").asText();
        assertThat(decodedCursor(first)).contains("vault:" + newestAuditId());
        assertThat(ofStream(readInbox(cursor), InboxItemDTO.STREAM_VAULT))
                .as("the same episode is not re-announced")
                .isEmpty();

        // A read after the cursor passed is a new episode — the cursor is the window.
        peerReadsDetail(sensitiveEntryId);
        JsonNode second = readInbox(cursor);
        List<JsonNode> again = ofStream(second, InboxItemDTO.STREAM_VAULT);
        assertThat(again).hasSize(1);
        assertThat(again.get(0).get("id").asLong()).isEqualTo(newestAuditId());
    }

    // ── Scenario 5: the reader's own read is its own doing ────────────────────

    @Test
    @DisplayName("the reader's OWN sensitive read never appears in its own inbox")
    void ownReadIsNotInOnesOwnInbox() throws Exception {
        authenticate(OWNER, readerId, peerTokenId,
                List.of(VaultScopes.VAULT_READ_PREFIX + sensitiveEntryId));
        mockMvc.perform(get("/api/v1/vault/entries/" + sensitiveEntryId))
                .andExpect(status().isOk());

        assertThat(auditRowCount("actor_id = " + readerId)).isEqualTo(1);
        assertThat(ofStream(readInbox(null), InboxItemDTO.STREAM_VAULT)).isEmpty();
    }

    // ── The user_id clause: another owner's vault is not this inbox's business ──

    @Test
    @DisplayName("a sensitive read in ANOTHER owner's vault never reaches this owner's agents")
    void anotherOwnersVaultIsNotInThisInbox() throws Exception {
        Long foreignTokenId = saveToken("wi151v-foreign-token", foreignId, otherId).getId();
        authenticate(OTHER, foreignId, foreignTokenId,
                List.of(VaultScopes.VAULT_READ_PREFIX + otherEntryId));
        mockMvc.perform(get("/api/v1/vault/entries/" + otherEntryId))
                .andExpect(status().isOk());

        assertThat(auditRowCount("user_id = " + otherId)).isEqualTo(1);
        assertThat(ofStream(readInbox(null), InboxItemDTO.STREAM_VAULT)).isEmpty();
    }

    // ── The entry_id clause: a collection read that served nothing has no episode ──

    @Test
    @DisplayName("a collection read that served no entry stays in the log and out of the inbox")
    void collectionReadWithoutServedEntryIsLoggedButNotAnnounced() throws Exception {
        peerListsNothing(sensitiveEntryId);

        assertThat(auditRowCount("entry_id IS NULL AND operation = 'list'")).isEqualTo(1);
        assertThat(ofStream(readInbox(null), InboxItemDTO.STREAM_VAULT)).isEmpty();
    }

    // ── A collection read that DID serve a sensitive entry is an episode ──────

    @Test
    @DisplayName("a list read whose grant serves a sensitive entry is announced with operation=list")
    void collectionReadServingSensitiveEntryIsAnnouncedAsList() throws Exception {
        peerListsGroup("/wi151v");

        JsonNode inbox = readInbox(null);
        List<JsonNode> vault = ofStream(inbox, InboxItemDTO.STREAM_VAULT);
        assertThat(vault).as("only the sensitive entry of the group is an episode")
                .hasSize(1);
        assertThat(vault.get(0).get("payload").get("entryId").asLong()).isEqualTo(sensitiveEntryId);
        assertThat(vault.get(0).get("payload").get("operation").asText()).isEqualTo("list");
        assertThat(vault.get(0).get("kind").asText()).isEqualTo("list");
    }

    // ── The null-actor branch: an unbound token read is exactly the incident's read ──

    @Test
    @DisplayName("a read by a token bound to NO actor is announced — without a subject handle")
    void unboundTokenReadIsAnnouncedWithoutSubjectHandle() throws Exception {
        authenticate(OWNER, null, unboundTokenId,
                List.of(VaultScopes.VAULT_READ_PREFIX + sensitiveEntryId));
        mockMvc.perform(get("/api/v1/vault/entries/" + sensitiveEntryId))
                .andExpect(status().isOk());

        assertThat(auditRowCount("actor_id IS NULL")).isEqualTo(1);
        List<JsonNode> vault = ofStream(readInbox(null), InboxItemDTO.STREAM_VAULT);
        assertThat(vault).hasSize(1);
        JsonNode item = vault.get(0);
        assertThat(item.get("payload").has("subjectActorId")).isFalse();
        assertThat(item.get("payload").has("subjectActorHandle")).isFalse();
        assertThat(item.get("body").asText()).contains("not bound to an actor");
    }

    // ── Scenario 6: two id-spaces — the marker never moves the vault position ──

    @Test
    @DisplayName("mark-seen(event id) never moves the vault position; the cursor does; "
            + "a cursor written before the stream exists is accepted and reads it from its start")
    void markerAndCursorAreDifferentIdSpacesAndOldCursorsStillWork() throws Exception {
        // The reader holds an item, so its event stream has a real newest event id.
        authenticateReader();
        Map<String, Object> itemBody = new HashMap<>();
        itemBody.put("projectId", publicProjectId);
        itemBody.put("title", "wi151v held item");
        Long itemId = objectMapper.readTree(mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(itemBody)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asLong();
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ready\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/claim"))
                .andExpect(status().isOk());

        peerReadsDetail(sensitiveEntryId);
        long auditId = newestAuditId();

        // (a) A cursor written BEFORE the vault stream existed — seven positions — is
        // accepted and the vault stream is read from its start: "the upgrade is late".
        String legacyCursor = Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("item:0,comment:0,mention:0,released:0,events:0,escalation:0,window_closing:0")
                        .getBytes(StandardCharsets.UTF_8));
        assertThat(ofStream(readInbox(legacyCursor), InboxItemDTO.STREAM_VAULT))
                .as("a seven-position cursor still sees the vault stream")
                .hasSize(1);

        // (b) mark-seen with an event id — and even with THIS vault row's id, which is a
        // number from a different sequence — must not acknowledge the vault item.
        authenticateReader();
        mockMvc.perform(post("/api/v1/actors/" + readerId + "/inbox/mark-seen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventId\":" + auditId + "}"))
                .andExpect(status().isNoContent());
        assertThat(ofStream(readInbox(null), InboxItemDTO.STREAM_VAULT))
                .as("mark-seen(event id) moved the marker, not the vault position")
                .hasSize(1);

        // (c) mark-seen with before=cursor moves the marker to the cursor's event
        // positions — and still does not move the vault position.
        JsonNode first = readInbox(null);
        String cursor = first.get("nextCursor").asText();
        authenticateReader();
        mockMvc.perform(post("/api/v1/actors/" + readerId + "/inbox/mark-seen")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"before\":\"" + cursor + "\"}"))
                .andExpect(status().isNoContent());
        assertThat(ofStream(readInbox(null), InboxItemDTO.STREAM_VAULT))
                .as("before=cursor acknowledges events, never vault rows")
                .hasSize(1);

        // (d) Only the cursor moves the vault position: polling WITH the cursor the poll
        // returned retires the episode.
        assertThat(decodedCursor(first)).contains("vault:" + auditId);
        assertThat(ofStream(readInbox(cursor), InboxItemDTO.STREAM_VAULT))
                .as("the cursor is the only thing that advances the vault position")
                .isEmpty();
    }

    // ── Scenario 7: the merged chronological page ─────────────────────────────

    @Test
    @DisplayName("the vault item merges into the chronological page between the other streams' items")
    void vaultItemMergesChronologically() throws Exception {
        // The reader holds an item and gets a note before and after the read.
        authenticateReader();
        Map<String, Object> itemBody = new HashMap<>();
        itemBody.put("projectId", publicProjectId);
        itemBody.put("title", "wi151v merge item");
        Long itemId = objectMapper.readTree(mockMvc.perform(post("/api/v1/work-items")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(itemBody)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asLong();
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ready\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/claim"))
                .andExpect(status().isOk());

        authenticateReader();
        postNote(itemId, "wi151v note before");
        Thread.sleep(15);
        peerReadsDetail(sensitiveEntryId);
        Thread.sleep(15);
        authenticateReader();
        postNote(itemId, "wi151v note after");

        JsonNode inbox = readInbox(null);
        List<JsonNode> relevant = new ArrayList<>();
        inbox.get("items").forEach(node -> {
            String stream = node.get("stream").asText();
            if (InboxItemDTO.STREAM_VAULT.equals(stream)
                    || (InboxItemDTO.STREAM_COMMENT.equals(stream)
                    && node.hasNonNull("body")
                    && node.get("body").asText().startsWith("wi151v note"))) {
                relevant.add(node);
            }
        });

        assertThat(relevant).extracting(node -> node.get("stream").asText())
                .containsExactly("comment", "vault", "comment");
        assertThat(relevant.get(1).get("createdAt").asText())
                .isGreaterThan(relevant.get(0).get("createdAt").asText())
                .isLessThan(relevant.get(2).get("createdAt").asText());
    }

    private void postNote(Long itemId, String text) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("kind", "note");
        body.put("body", text);
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated());
    }
}