package com.wiki4ai.service;

import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.WorkItemQueueDTO;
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
import com.wiki4ai.repository.WorkItemRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-244 follow-up: two writers of ONE actor's queue must not duplicate a
 * position or lose each other.
 *
 * <p>The queue is one label token {@code queue:<actorId>:<position>} per item, so
 * its invariant — positions form a dense 1..n permutation — spans MANY work-item
 * rows. {@code @Version} on WorkItem only fights writers of the SAME row: two
 * concurrent {@code setQueue} calls whose touched rows are disjoint both commit
 * and hand the same position to two items (the duplicate binding), and two calls
 * whose rows overlap die on an OptimisticLockException instead of serialising.
 * The fix is the mutex the system already uses for every other multi-row ordered
 * list (WIKI4AI-197 documents, WIKI4AI-200 per-user order): a pessimistic write
 * lock on a row that always exists, taken before the list is read.</p>
 *
 * <h2>Why the assertions are about shape, not about who won</h2>
 * Which edit wins is timing. What must hold however the two interleave is that
 * the stored positions are still a dense permutation with one token per item —
 * a duplicate position is exactly what a lost writer produces. Same stance as
 * {@link PerUserOrderingConcurrencyTest}, whose H2 race setup (LOCK_TIMEOUT in
 * the test profile) this reuses.</p>
 *
 * <h2>Why these tests are not {@code @Transactional}</h2>
 * A {@code @Transactional} test method rolls back instead of committing, so a
 * second thread could never see — or fight with — the first one's locks. Every
 * write here goes through the service's own {@code @Transactional} method on a
 * pool thread.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("WIKI4AI-244: two writers of one actor's queue")
class WorkItemQueueConcurrencyTest {

    private static final String OWNER = "q244race-owner";
    private static final String AGENT = "q244race-agent";

    @Autowired
    private WorkItemQueueService workItemQueueService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private WorkItemRepository workItemRepository;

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
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    private Long projectId;
    private Long agentId;

    @BeforeEach
    void setUp() {
        cleanState();
        User owner = new User();
        owner.setUsername(OWNER);
        owner.setEmail(OWNER + "@test.local");
        owner.setPassword("not-a-real-hash");
        owner.setRole(Role.USER);
        userRepository.save(owner);

        Actor actor = new Actor();
        actor.setHandle(AGENT);
        actor.setKind(Actor.KIND_AGENT);
        actor.setOwnerUserId(owner.getId());
        agentId = actorRepository.save(actor).getId();

        projectId = projectService.createProject(
                ProjectCreateDTO.builder().name("Q244 Race").visibility(Project.VISIBILITY_PUBLIC).build(),
                OWNER).getId();
    }

    @AfterEach
    void tearDown() {
        cleanState();
    }

    /** Children first: comments -> work_items -> project_actors -> permissions -> tokens -> actors -> projects -> users. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);
    }

    private Long newItem(String title, String labels) {
        return workItemRepository.save(WorkItem.builder()
                .projectId(projectId)
                .title(title)
                .labels(labels)
                .build()).getId();
    }

    /** The stored queue positions, as the read path sees them. */
    private List<Integer> storedPositions() {
        return workItemQueueService.getQueue(projectId, agentId, OWNER).getEntries().stream()
                .map(e -> e.getPosition())
                .collect(Collectors.toList());
    }

    /** Count of raw {@code queue:<agentId>:} tokens across all items — the DB-side count(*). */
    private long rawQueueTokens() {
        String prefix = WorkItemQueueService.QUEUE_LABEL_PREFIX + agentId + ":";
        return workItemRepository.findByProjectIdOrderByCreatedAtDesc(projectId).stream()
                .flatMap(item -> List.of(item.getLabels() == null ? new String[0]
                        : item.getLabels().split(",")).stream())
                .map(String::trim)
                .filter(l -> l.startsWith(prefix))
                .count();
    }

    /**
     * Run two calls on two threads released at the same instant and return whatever
     * they threw (null entries mean the call succeeded). Same harness as
     * PerUserOrderingConcurrencyTest.
     */
    private List<Throwable> race(Runnable first, Runnable second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
            Future<?> a = pool.submit(() -> {
                awaitQuietly(barrier);
                try {
                    first.run();
                } catch (Throwable t) {
                    failures.add(t);
                }
            });
            Future<?> b = pool.submit(() -> {
                awaitQuietly(barrier);
                try {
                    second.run();
                } catch (Throwable t) {
                    failures.add(t);
                }
            });
            a.get(30, TimeUnit.SECONDS);
            b.get(30, TimeUnit.SECONDS);
            return failures;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitQuietly(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // A broken barrier still runs the body; the assertions below decide.
        }
    }

    // =======================================================================

    @Test
    @DisplayName("two concurrent queue edits over disjoint items leave no duplicate position")
    void twoDisjointEditsDoNotDuplicateAPosition() throws Exception {
        // The lost-writer shape @Version cannot catch: the two transactions touch
        // disjoint rows, both commit, and without a queue-level mutex both hand
        // position 1 (and 2, 3) to two different items.
        Long a = newItem("A", null);
        Long b = newItem("B", null);
        Long c = newItem("C", null);
        Long d = newItem("D", null);
        Long e = newItem("E", null);
        Long f = newItem("F", null);

        List<Throwable> failures = race(
                () -> workItemQueueService.setQueue(projectId, agentId, List.of(a, b, c), OWNER),
                () -> workItemQueueService.setQueue(projectId, agentId, List.of(d, e, f), OWNER));

        assertThat(failures).isEmpty();

        List<Integer> positions = storedPositions();
        assertThat(positions)
                .as("count(*) and count(DISTINCT position) must agree — a duplicate "
                        + "position is a lost writer")
                .doesNotHaveDuplicates();
        assertThat(rawQueueTokens())
                .as("exactly one queue token per queued item — never a second binding")
                .isEqualTo(positions.size());
    }

    @Test
    @DisplayName("two concurrent identical attaches both succeed and leave exactly one binding")
    void twoIdenticalAttachesProduceOneResult() throws Exception {
        // "druhý attach tej istej väzby = úspešná no-op, nikdy nie druhý riadok":
        // serialised, the second call is a content no-op. Without the mutex the
        // two calls fight on @Version and one dies with OptimisticLockException.
        Long a = newItem("A", null);
        Long b = newItem("B", null);

        List<Throwable> failures = race(
                () -> workItemQueueService.setQueue(projectId, agentId, List.of(a, b), OWNER),
                () -> workItemQueueService.setQueue(projectId, agentId, List.of(a, b), OWNER));

        assertThat(failures)
                .as("the second identical attach must succeed as a no-op, not die on a "
                        + "version fight and not create a second token")
                .isEmpty();
        assertThat(storedPositions()).containsExactlyInAnyOrder(1, 2);
        assertThat(rawQueueTokens()).isEqualTo(2);
    }

    @Test
    @DisplayName("two concurrent detaches of the same item change it exactly once")
    void twoDetachesChangeTheItemOnce() throws Exception {
        Long a = newItem("A", "bug");
        Long b = newItem("B", null);
        workItemQueueService.setQueue(projectId, agentId, List.of(a, b), OWNER);

        List<Throwable> failures = race(
                () -> workItemQueueService.setQueue(projectId, agentId, List.of(b), OWNER),
                () -> workItemQueueService.setQueue(projectId, agentId, List.of(b), OWNER));

        assertThat(failures)
                .as("the second detach must succeed as a no-op, not die on a version fight")
                .isEmpty();

        WorkItem itemA = workItemRepository.findById(a).orElseThrow();
        assertThat(itemA.getLabels())
                .as("detach removes only the queue token — the unrelated label survives")
                .isEqualTo("bug");
        assertThat(storedPositions()).containsExactly(1);
        assertThat(rawQueueTokens()).isEqualTo(1);
    }

    @Test
    @DisplayName("sequential: second attach is a no-op, detach of an absent binding changes nothing")
    void sequentialAttachDetachIsIdempotent() {
        Long a = newItem("A", "bug");
        Long b = newItem("B", null);

        workItemQueueService.setQueue(projectId, agentId, List.of(a, b), OWNER);
        workItemQueueService.setQueue(projectId, agentId, List.of(a, b), OWNER);
        assertThat(storedPositions()).containsExactlyInAnyOrder(1, 2);
        assertThat(rawQueueTokens()).isEqualTo(2);

        // Detach of a binding that does not exist: clear answer (200, queue
        // unchanged), never a silent destructive action on the other item.
        WorkItemQueueDTO after = workItemQueueService.setQueue(projectId, agentId, List.of(a, b), OWNER);
        assertThat(after.getEntries()).hasSize(2);
        WorkItem itemA = workItemRepository.findById(a).orElseThrow();
        assertThat(itemA.getLabels()).contains("bug");
    }
}
