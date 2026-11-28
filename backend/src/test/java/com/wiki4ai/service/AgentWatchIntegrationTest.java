package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.model.WorkItemComment;
import com.wiki4ai.model.WorkItemEvent;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WorkItemCommentRepository;
import com.wiki4ai.repository.WorkItemEventRepository;
import com.wiki4ai.repository.WorkItemRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-239: the stalled-agent and idle-queue watch.
 * <p>
 * The acceptance core is the episode rule — <b>one notification per episode, never
 * one per minute</b> — and these tests are its executable statement: two further
 * sweeps over an unchanged stalled (or idle) state produce nothing, and a second
 * notification appears only once the episode has demonstrably ended and restarted
 * (the agent showed activity / the project held something again, and the state went
 * quiet afterwards).
 * <p>
 * The sweep is called directly ({@code scanAll()}), exactly like the lease reaper's
 * {@code releaseExpired()}: the test profile has no scheduler, so what ran is exactly
 * what is asserted. Timestamps that must sit in the past are written as past values
 * (events honour a supplied {@code createdAt}); item timestamps are backdated through
 * the database because {@code WorkItem.onCreate} restamps them on every insert. The
 * notification comments are backdated the same way — that is not simulating the API
 * (comments are immutable through it) but moving the wall clock of the episode
 * forward without waiting 25 real minutes.
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
class AgentWatchIntegrationTest {

    private static final String OWNER = "wi239-owner";
    private static final String AGENT_HANDLE = "wi239-agent";
    private static final String DIRECTOR_HANDLE = "wi239-director";

    @Autowired
    private AgentWatchService agentWatchService;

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
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private Long projectId;
    private Long agentActorId;
    private Long directorActorId;

    @BeforeEach
    void setUp() {
        cleanState();
        saveUser(OWNER, Role.USER);
        directorActorId = saveActor(DIRECTOR_HANDLE).getId();
        agentActorId = saveActor(AGENT_HANDLE).getId();
        projectId = saveProject("WI239 Watch").getId();
        assign(projectId, directorActorId, ProjectActor.ROLE_ADMIN);
        assign(projectId, agentActorId, ProjectActor.ROLE_WORKER);
    }

    private void cleanState() {
        // project_permissions first. It is the only FK onto projects that neither the
        // database nor JPA cleans up for us: Hibernate never emits ON DELETE CASCADE for a
        // @ManyToOne, so the test schema (built from the entities, Flyway is off here) has
        // a plain constraint, and `Project` has no mapping for permissions at all — it maps
        // documents and child projects with cascade, permissions are reached only from
        // their own side. Prod is safe because ProjectService.deleteProject removes the
        // permission rows itself; a test that calls projectRepository.deleteAll() is not.
        //
        // The rows are not even this class's: PermissionService hands the owner MANAGE on
        // the checked path, so any class that touches a project can leave one behind, and
        // whichever class surefire ran before this one is the one that reddens it. CI showed
        // exactly that — pipelines 3178 and 3182, `delete from projects where id=?`,
        // H2 23503 on PROJECT_PERMISSIONS(PROJECT_ID) -> PROJECTS(ID).
        // ... and project_permission_values before those rows. The list of permissions is
        // an @ElementCollection, so its rows live in their own table with a plain FK onto
        // project_permissions and no cascade in this schema. Hibernate removes them with
        // their owner; raw JDBC has to do it in that order or the parent delete is refused.
        jdbcTemplate.execute("DELETE FROM project_permission_values");
        jdbcTemplate.execute("DELETE FROM project_permissions");
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);
    }

    // ── Rule 1: agent_stalled ─────────────────────────────────────────────────

    @Test
    @DisplayName("agent_stalled: once per episode — the second and third sweep produce nothing")
    void stalledFiresOncePerEpisode() {
        WorkItem item = saveItem("running work", WorkItem.STATUS_RUNNING, agentActorId, null);
        actorRepository.findById(agentActorId).ifPresent(a -> {
            a.setLastSeenAt(LocalDateTime.now().minusMinutes(30));
            actorRepository.save(a);
        });

        assertThat(agentWatchService.scanAll()).isEqualTo(1);

        List<WorkItemComment> notices = stallNotices();
        assertThat(notices).hasSize(1);
        Map<String, Object> payload = payloadOf(notices.get(0));
        assertThat(payload.get(AgentWatchService.AGENT_STALLED_FOR_FIELD)).isEqualTo(AGENT_HANDLE);
        assertThat(payload.get(WorkItemCommentContract.HANDOFF_TARGET_FIELD)).isEqualTo(DIRECTOR_HANDLE);

        // The board marker is on the card.
        assertThat(labelsOf(item.getId())).contains(AgentWatchService.WATCH_STALL_LABEL);

        // The acceptance criterion: the episode is unchanged, so nothing repeats.
        assertThat(agentWatchService.scanAll()).isZero();
        assertThat(agentWatchService.scanAll()).isZero();
        assertThat(stallNotices()).hasSize(1);
    }

    @Test
    @DisplayName("agent_stalled: activity ends the episode; a later stall notifies again")
    void stalledEpisodeRestartsAfterActivity() {
        saveItem("running work", WorkItem.STATUS_RUNNING, agentActorId, null);
        actorRepository.findById(agentActorId).ifPresent(a -> {
            a.setLastSeenAt(LocalDateTime.now().minusMinutes(30));
            actorRepository.save(a);
        });
        assertThat(agentWatchService.scanAll()).isEqualTo(1);

        // The agent shows activity again — the episode is over, nothing fires.
        WorkItem item = workItemRepository
                .findByStatusOrderByCreatedAtDesc(WorkItem.STATUS_RUNNING).get(0);
        WorkItemEvent renewal = WorkItemEvent.builder()
                .workItemId(item.getId())
                .actorId(agentActorId)
                .event(WorkItemEvent.EVENT_LEASE_EXTENDED)
                .createdAt(LocalDateTime.now().minusMinutes(10))
                .build();
        workItemEventRepository.save(renewal);
        assertThat(agentWatchService.scanAll()).isZero();
        assertThat(stallNotices()).hasSize(1);

        // Time passes after that activity and the agent goes quiet again: the stored
        // notification now predates the agent's last activity, so the new episode
        // notifies. (Backdating the comment row is the wall clock moving forward;
        // the comment itself is immutable through the API.)
        jdbcTemplate.update("UPDATE work_item_comments SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(90)),
                stallNotices().get(0).getId());
        jdbcTemplate.update("UPDATE work_item_events SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(40)),
                renewal.getId());

        assertThat(agentWatchService.scanAll()).isEqualTo(1);
        assertThat(stallNotices()).hasSize(2);
    }

    @Test
    @DisplayName("agent_stalled: an agent active within the threshold never notifies")
    void activeAgentIsNotStalled() {
        saveItem("running work", WorkItem.STATUS_RUNNING, agentActorId, null);
        actorRepository.findById(agentActorId).ifPresent(a -> {
            a.setLastSeenAt(LocalDateTime.now().minusMinutes(5));
            actorRepository.save(a);
        });
        assertThat(agentWatchService.scanAll()).isZero();
        assertThat(stallNotices()).isEmpty();
    }

    @Test
    @DisplayName("per-project thresholds: watch:stall-minutes=5 label overrides the default 25")
    void perProjectThresholdOverride() {
        saveItem("running work", WorkItem.STATUS_RUNNING, agentActorId,
                List.of("watch:stall-minutes=5"));
        actorRepository.findById(agentActorId).ifPresent(a -> {
            a.setLastSeenAt(LocalDateTime.now().minusMinutes(10));
            actorRepository.save(a);
        });
        assertThat(agentWatchService.scanAll()).isEqualTo(1);
        assertThat(stallNotices()).hasSize(1);
    }

    @Test
    @DisplayName("watch:off label opts the project out of the sweep entirely")
    void watchOffLabelSkipsProject() {
        saveItem("running work", WorkItem.STATUS_RUNNING, agentActorId, List.of("watch:off"));
        actorRepository.findById(agentActorId).ifPresent(a -> {
            a.setLastSeenAt(LocalDateTime.now().minusMinutes(120));
            actorRepository.save(a);
        });
        assertThat(agentWatchService.scanAll()).isZero();
        assertThat(workItemCommentRepository.findByWorkItemIdIn(allItemIds())).isEmpty();
    }

    // ── Rule 2: queue_idle ────────────────────────────────────────────────────

    @Test
    @DisplayName("queue_idle: once per episode — the second and third sweep produce nothing")
    void queueIdleFiresOncePerEpisode() {
        WorkItem ready = saveItem("unclaimed work", WorkItem.STATUS_READY, null, null);
        backdateItemCreatedAt(ready.getId(), 60);

        assertThat(agentWatchService.scanAll()).isEqualTo(1);

        List<WorkItemComment> notices = idleNotices();
        assertThat(notices).hasSize(1);
        Map<String, Object> payload = payloadOf(notices.get(0));
        Project project = projectRepository.findById(projectId).orElseThrow();
        assertThat(payload.get(AgentWatchService.QUEUE_IDLE_FOR_FIELD)).isEqualTo(project.getSlug());
        assertThat(payload.get(WorkItemCommentContract.HANDOFF_TARGET_FIELD)).isEqualTo(DIRECTOR_HANDLE);
        assertThat(labelsOf(ready.getId())).contains(AgentWatchService.WATCH_QUEUE_IDLE_LABEL);

        assertThat(agentWatchService.scanAll()).isZero();
        assertThat(agentWatchService.scanAll()).isZero();
        assertThat(idleNotices()).hasSize(1);
    }

    @Test
    @DisplayName("queue_idle: a claim ends the episode and clears the marker; a later idle notifies again")
    void queueIdleEpisodeRestartsAfterHold() {
        WorkItem ready = saveItem("unclaimed work", WorkItem.STATUS_READY, null, null);
        backdateItemCreatedAt(ready.getId(), 60);
        assertThat(agentWatchService.scanAll()).isEqualTo(1);

        // Something gets held ten minutes ago — the idle clock restarts and the
        // board marker goes away with the episode.
        WorkItemEvent claimed = WorkItemEvent.builder()
                .workItemId(ready.getId())
                .actorId(agentActorId)
                .event(WorkItemEvent.EVENT_CLAIMED)
                .createdAt(LocalDateTime.now().minusMinutes(10))
                .build();
        workItemEventRepository.save(claimed);
        assertThat(agentWatchService.scanAll()).isZero();
        assertThat(labelsOf(ready.getId())).doesNotContain(AgentWatchService.WATCH_QUEUE_IDLE_LABEL);

        // Time passes after the hold; the project is idle again past the threshold
        // and the stored notification predates the hold — a new episode notifies.
        jdbcTemplate.update("UPDATE work_item_comments SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(120)),
                idleNotices().get(0).getId());
        jdbcTemplate.update("UPDATE work_item_events SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(40)),
                claimed.getId());

        assertThat(agentWatchService.scanAll()).isEqualTo(1);
        assertThat(idleNotices()).hasSize(2);
    }

    @Test
    @DisplayName("queue_idle: a held item means the queue is not idle, however old the ready items are")
    void heldWorkSuppressesQueueIdle() {
        WorkItem ready = saveItem("unclaimed work", WorkItem.STATUS_READY, null, null);
        backdateItemCreatedAt(ready.getId(), 60);
        saveItem("held work", WorkItem.STATUS_RUNNING, agentActorId, null);
        assertThat(agentWatchService.scanAll()).isZero();
        assertThat(idleNotices()).isEmpty();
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

    private Actor saveActor(String handle) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setOwnerUserId(userRepository.findByUsername(OWNER).orElseThrow().getId());
        return actorRepository.save(actor);
    }

    private Project saveProject(String name) {
        Project project = Project.builder()
                .name(name)
                .slug(Project.generateSlug(name))
                .visibility(Project.VISIBILITY_PUBLIC)
                .owner(userRepository.findByUsername(OWNER).orElseThrow())
                .build();
        return projectRepository.save(project);
    }

    private void assign(Long projectId, Long actorId, String role) {
        ProjectActor assignment = new ProjectActor();
        assignment.setProjectId(projectId);
        assignment.setActorId(actorId);
        assignment.setRole(role);
        projectActorRepository.save(assignment);
    }

    private WorkItem saveItem(String title, String status, Long assigneeId, List<String> labels) {
        WorkItem item = WorkItem.builder()
                .projectId(projectId)
                .title(title)
                .status(status)
                .assigneeActorId(assigneeId)
                .labels(labels == null ? null : String.join(",", labels))
                .build();
        return workItemRepository.save(item);
    }

    /** WorkItem.onCreate restamps createdAt on insert; the watch needs old items. */
    private void backdateItemCreatedAt(Long itemId, long minutesAgo) {
        jdbcTemplate.update("UPDATE work_items SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusMinutes(minutesAgo)), itemId);
    }

    private List<Long> allItemIds() {
        return workItemRepository.findByProjectIdOrderByCreatedAtDesc(projectId)
                .stream().map(WorkItem::getId).toList();
    }

    private List<WorkItemComment> stallNotices() {
        return noticesCarrying(AgentWatchService.AGENT_STALLED_FOR_FIELD);
    }

    private List<WorkItemComment> idleNotices() {
        return noticesCarrying(AgentWatchService.QUEUE_IDLE_FOR_FIELD);
    }

    private List<WorkItemComment> noticesCarrying(String field) {
        return workItemCommentRepository.findByWorkItemIdIn(allItemIds()).stream()
                .filter(c -> WorkItemComment.KIND_HANDOFF.equals(c.getKind()))
                .filter(c -> payloadOf(c).containsKey(field))
                .toList();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> payloadOf(WorkItemComment comment) {
        try {
            return comment.getPayload() == null
                    ? Map.of()
                    : objectMapper.readValue(comment.getPayload(), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> labelsOf(Long itemId) {
        return workItemRepository.findById(itemId)
                .map(WorkItem::getLabels)
                .map(l -> l == null ? List.<String>of() : List.of(l.split(",")))
                .orElse(List.of());
    }
}
