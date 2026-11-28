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

import java.sql.Timestamp;
import java.time.LocalDateTime;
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
 * WIKI4AI-214: a lease that is about to be taken says so, and the item it was taken from
 * stays reserved for the actor that lost it for a moment.
 *
 * <h2>The incident</h2>
 * On 2026-11-18 a sweep released three items from agents that were still working on them —
 * a subagent had simply run past the 45-minute TTL. The agents were not told. They found
 * out an hour later, from another agent's comment, by which time the items were {@code
 * ready}, claimed by somebody else, and two agents had edited the same code. The system
 * had recorded the loss in its own audit trail and told nobody who could still act on it.
 *
 * <h2>What this class pins</h2>
 * <ol>
 *   <li>a warning arrives while acting on it is still possible, once per lease window —
 *       a sweep that runs every minute must not fill an inbox with the same warning;</li>
 *   <li>the warning goes to the holder, and to nobody else;</li>
 *   <li>a renewal earns a fresh warning, because the window it warns about is new;</li>
 *   <li>an item the reaper took is reserved for the actor that lost it, briefly, and the
 *       409 says until when — an agent that gets a bare 409 cannot decide whether to wait
 *       or move on.</li>
 * </ol>
 *
 * <p>Leases are moved with native SQL rather than by waiting for a TTL: the behaviour under
 * test is about a point in time, and a test that sleeps for 45 minutes is a test that gets
 * deleted. The events themselves are always written by the production code path.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-214: lease warning before expiry, grace after a reap")
class WorkItemLeaseNoticeIntegrationTest {

    private static final String OWNER = "w214_owner";
    private static final String OTHER = "w214_other";
    private static final String HOLDER_HANDLE = "w214-holder";
    private static final String SEEKER_HANDLE = "w214-seeker";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemService workItemService;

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

    private Long holderActorId;
    private Long seekerActorId;
    private Long projectId;

    // ── Fixtures ──────────────────────────────────────────────────────────────

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(OTHER, Role.USER);
        holderActorId = saveActor(HOLDER_HANDLE, OWNER).getId();
        seekerActorId = saveActor(SEEKER_HANDLE, OTHER).getId();

        projectId = projectService.createProject(
                ProjectCreateDTO.builder()
                        .name("WI214 Public")
                        .visibility(Project.VISIBILITY_PUBLIC)
                        .build(),
                OWNER).getId();
        addProjectActor(projectId, holderActorId, ProjectActor.ROLE_WORKER);
        addProjectActor(projectId, seekerActorId, ProjectActor.ROLE_WORKER);

        authenticate(OWNER, holderActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

    /** events → comments → items → project_actors → permissions → tokens → actors → projects → users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_events");
        jdbcTemplate.execute("DELETE FROM work_item_comments");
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

    /** An item the HOLDER created and claimed. */
    private Long createItemClaimedByHolder(String title) throws Exception {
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

    /**
     * Move a lease to an instant of our choosing.
     *
     * <p>Native SQL, and only the timestamp: the lease is a point in time and a test that
     * waits 45 minutes for one is a test that gets deleted. Everything else — the sweep,
     * the warning, the event, the claim — runs through production code.</p>
     */
    private void setLeaseExpiresAt(Long itemId, LocalDateTime when) {
        jdbcTemplate.update("UPDATE work_items SET lease_expires_at = ? WHERE id = ?",
                Timestamp.valueOf(when), itemId);
    }

    /** Same argument for the past: the reap itself is still done by the real sweep. */
    private void backdateEvent(Long eventId, LocalDateTime when) {
        jdbcTemplate.update("UPDATE work_item_events SET created_at = ? WHERE id = ?",
                Timestamp.valueOf(when), eventId);
    }

    private List<WorkItemEvent> eventsOf(Long itemId, String event) {
        return workItemEventRepository.findByWorkItemIdOrderByCreatedAtAscIdAsc(itemId).stream()
                .filter(candidate -> event.equals(candidate.getEvent()))
                .toList();
    }

    private JsonNode readInbox(Long actorId, String username) throws Exception {
        authenticate(username, actorId);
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

    private void claimExpecting(Long itemId, int expectedStatus, String bodyMustContain) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/work-items/" + itemId + "/claim"))
                .andExpect(status().is(expectedStatus))
                .andReturn();
        if (bodyMustContain != null) {
            String response = result.getResponse().getContentAsString();
            assertThat(response).contains(bodyMustContain);
        }
    }

    // ── The warning ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("the holder is told before the TTL passes")
    class Warning {

        @Test
        @DisplayName("one warning per lease window, however many sweeps fall inside it")
        void warnsOncePerLeaseWindow() throws Exception {
            Long itemId = createItemClaimedByHolder("WI214 warn once");
            LocalDateTime lease = LocalDateTime.now().plusMinutes(5);
            setLeaseExpiresAt(itemId, lease);

            assertThat(workItemService.warnExpiringLeases()).isEqualTo(1);
            assertThat(workItemService.warnExpiringLeases())
                    .as("the same expiry warned twice is an inbox full of one message")
                    .isZero();
            assertThat(workItemService.warnExpiringLeases()).isZero();

            List<WorkItemEvent> warnings = eventsOf(itemId, WorkItemEvent.EVENT_LEASE_EXPIRING);
            assertThat(warnings).hasSize(1);
            assertThat(warnings.get(0).getActorId())
                    .as("the warning is about the holder, so it is addressed to the holder")
                    .isEqualTo(holderActorId);
        }

        @Test
        @DisplayName("the warning reaches the holder's inbox and nobody else's")
        void warningIsDeliveredToTheHolderOnly() throws Exception {
            Long itemId = createItemClaimedByHolder("WI214 warning inbox");
            LocalDateTime lease = LocalDateTime.now().plusMinutes(4);
            setLeaseExpiresAt(itemId, lease);
            workItemService.warnExpiringLeases();

            List<JsonNode> mine = streamOf(readInbox(holderActorId, OWNER), "released");
            assertThat(mine).hasSize(1);
            assertThat(mine.get(0).get("kind").asText()).isEqualTo("lease_expiring");
            assertThat(mine.get(0).get("payload").get("leaseExpiresAt").asText())
                    .startsWith(lease.withNano(0).toString().substring(0, 16));
            assertThat(mine.get(0).get("title").asText()).isEqualTo("WI214 warning inbox");

            assertThat(streamOf(readInbox(seekerActorId, OTHER), "released"))
                    .as("a warning about somebody else's lease is not mine to read")
                    .isEmpty();
        }

        @Test
        @DisplayName("a renewal is not warned about twice; a different window earns a new warning")
        void renewalChangesTheWindow() throws Exception {
            Long itemId = createItemClaimedByHolder("WI214 renew warns again");
            setLeaseExpiresAt(itemId, LocalDateTime.now().plusMinutes(5));
            assertThat(workItemService.warnExpiringLeases()).isEqualTo(1);

            authenticate(OWNER, holderActorId);
            mockMvc.perform(post("/api/v1/work-items/" + itemId + "/lease"))
                    .andExpect(status().isOk());

            // The lease is now 45 minutes away: the window that was warned about no longer
            // exists, and the new one is not close enough to warn about. Sweeping now must
            // write nothing — repeating the old warning would tell the holder something
            // that stopped being true a minute ago.
            assertThat(workItemService.warnExpiringLeases()).isZero();

            // A lease that lands inside the horizon again is a different window and earns
            // its own warning.
            setLeaseExpiresAt(itemId, LocalDateTime.now().plusMinutes(6));
            assertThat(workItemService.warnExpiringLeases()).isEqualTo(1);
            assertThat(eventsOf(itemId, WorkItemEvent.EVENT_LEASE_EXPIRING)).hasSize(2);
        }

        @Test
        @DisplayName("a lease that is not close is not warned about")
        void distantLeaseIsSilent() throws Exception {
            Long itemId = createItemClaimedByHolder("WI214 distant");
            setLeaseExpiresAt(itemId, LocalDateTime.now().plusMinutes(40));

            assertThat(workItemService.warnExpiringLeases()).isZero();
            assertThat(eventsOf(itemId, WorkItemEvent.EVENT_LEASE_EXPIRING)).isEmpty();
        }

        @Test
        @DisplayName("the warning and the loss are in one stream, so the story is not split")
        void warningAndLossShareOneStream() throws Exception {
            Long itemId = createItemClaimedByHolder("WI214 both halves");
            setLeaseExpiresAt(itemId, LocalDateTime.now().plusMinutes(3));
            workItemService.warnExpiringLeases();
            setLeaseExpiresAt(itemId, LocalDateTime.now().minusMinutes(1));
            workItemService.releaseExpiredLeases();

            List<JsonNode> mine = streamOf(readInbox(holderActorId, OWNER), "released");
            List<String> kinds = mine.stream().map(node -> node.get("kind").asText()).toList();
            assertThat(kinds)
                    .as("an agent that reads one stream must see the warning and the loss, "
                            + "not the loss alone with no context")
                    .containsExactlyInAnyOrder("lease_expiring", "lease_expired");
        }
    }

    // ── The grace window ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("an item the reaper took stays with the actor that lost it, briefly")
    class Grace {

        @Test
        @DisplayName("a foreign actor is 409 inside the window, and the 409 says until when")
        void foreignActorWaits() throws Exception {
            Long itemId = createItemClaimedByHolder("WI214 grace 409");
            setLeaseExpiresAt(itemId, LocalDateTime.now().minusMinutes(1));
            assertThat(workItemService.releaseExpiredLeases()).isEqualTo(1);

            authenticate(OTHER, seekerActorId);
            claimExpecting(itemId, 409, WorkItemService.CLAIM_GRACE_TOKEN);
        }

        @Test
        @DisplayName("the actor that lost the lease may take it back immediately")
        void originalHolderReturns() throws Exception {
            Long itemId = createItemClaimedByHolder("WI214 grace holder");
            setLeaseExpiresAt(itemId, LocalDateTime.now().minusMinutes(1));
            workItemService.releaseExpiredLeases();

            authenticate(OWNER, holderActorId);
            claimExpecting(itemId, 200, null);
        }

        @Test
        @DisplayName("a reap that named no actor reserves the item for nobody")
        void reapWithoutActorGrantsNobody() throws Exception {
            Long itemId = createItemClaimedByHolder("WI214 grace no actor");
            // The broken shape WIKI4AI-170 heals: a claim-free state still holding a token.
            jdbcTemplate.update("UPDATE work_items SET status = 'ready', assignee_actor_id = null,"
                    + " lease_expires_at = null WHERE id = ?", itemId);
            assertThat(workItemService.clearStaleClaims()).isEqualTo(1);

            authenticate(OTHER, seekerActorId);
            claimExpecting(itemId, 200, null);
        }

        @Test
        @DisplayName("the window is measured from the reap, not from the instant the TTL passed")
        void windowStartsAtTheReap() throws Exception {
            Long itemId = createItemClaimedByHolder("WI214 window start");
            // The TTL passed twenty minutes ago; the sweep that noticed runs now. Measured
            // from the expiry the fifteen-minute window would be long closed and this claim
            // would succeed — which is the wrong answer, because the item only became
            // claimable at the sweep.
            setLeaseExpiresAt(itemId, LocalDateTime.now().minusMinutes(20));
            assertThat(workItemService.releaseExpiredLeases()).isEqualTo(1);

            authenticate(OTHER, seekerActorId);
            claimExpecting(itemId, 409, WorkItemService.CLAIM_GRACE_TOKEN);

            // Age the reap event itself and the window closes. This is the only place in
            // this class that writes an event's timestamp, and it writes it for the reason
            // the whole class exists: a test that waits out a grace period is a test that
            // gets deleted. The event was created by the production sweep, not by me.
            List<WorkItemEvent> reaps = eventsOf(itemId, WorkItemEvent.EVENT_LEASE_EXPIRED);
            assertThat(reaps).hasSize(1);
            backdateEvent(reaps.get(0).getId(), LocalDateTime.now().minusMinutes(20));
            claimExpecting(itemId, 200, null);
        }
    }

    // The two settings that switch these halves off are tested in
    // WorkItemLeaseNoticeSettingsIntegrationTest, a top-level class of its own: a property
    // source declared on a @Nested class does not reach the context the nested tests share
    // with their parent, and a test that silently runs with the parent's settings is a test
    // that proves nothing while looking like it does.
}
