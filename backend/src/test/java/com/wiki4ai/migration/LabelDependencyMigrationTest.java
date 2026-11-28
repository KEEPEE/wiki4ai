package com.wiki4ai.migration;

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
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.service.ProjectService;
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

import javax.sql.DataSource;
import java.sql.Connection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-236 (V40): the label→native translation, executed for real.
 * <p>
 * The tests run the migration over the H2 schema the entities build — the same
 * portable JDBC the Postgres apply in CI (D-106) will run. The mandated
 * coverage, one test each: existing {@code after:} labels become native edges;
 * a second run adds nothing (idempotency); no {@code after:} label is lost
 * while the 237 reorder still reads labels; a label cycle is not mechanically
 * converted and stays refused (409 {@code DEPENDENCY_CYCLE}); the queue scan
 * picks the same item before and after the migration; and the native gate
 * agrees with what the label showed (409 {@code DEPENDENCY_BLOCKED} on claim).
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@DisplayName("V40: migracia konvencie labelov na nativne zavyslosti (WIKI4AI-236)")
class LabelDependencyMigrationTest {

    private static final String OWNER = "wi236mig-owner";

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private ApiTokenRepository apiTokenRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ProjectService projectService;

    private Long projectId;
    private Long plannerActorId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();
        saveUser(OWNER, Role.USER);
        plannerActorId = saveActor("wi236mig-planner", OWNER).getId();
        projectId = projectService.createProject(
                ProjectCreateDTO.builder().name("WI236Mig Public")
                        .visibility(Project.VISIBILITY_PUBLIC).build(), OWNER).getId();
        assign(projectId, plannerActorId, ProjectActor.ROLE_PLANNER);
        authenticate(OWNER, plannerActorId);
    }

    /** Children first: campaign rows -> dependencies -> comments -> items -> rest. */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM campaign_dependencies");
        jdbcTemplate.execute("DELETE FROM campaign_items");
        jdbcTemplate.execute("DELETE FROM campaigns");
        jdbcTemplate.execute("DELETE FROM work_item_dependencies");
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        userRepository.findByUsername(OWNER).ifPresent(userRepository::delete);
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

    private Actor saveActor(String handle, String ownerUsername) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setOwnerUserId(userRepository.findByUsername(ownerUsername).orElseThrow().getId());
        return actorRepository.save(actor);
    }

    private void assign(Long projectId, Long actorId, String role) {
        ProjectActor assignment = new ProjectActor();
        assignment.setProjectId(projectId);
        assignment.setActorId(actorId);
        assignment.setRole(role);
        projectActorRepository.save(assignment);
    }

    private void authenticate(String username, Long actorId) {
        UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                username, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
        authentication.setDetails(new ApiTokenAuthenticationDetails(1L,
                userRepository.findByUsername(username).orElseThrow().getId(), actorId,
                List.of("read", "write")));
        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    private Long createItem(String title, String externalRef, List<String> labels) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("projectId", projectId);
        body.put("title", title);
        if (externalRef != null) {
            body.put("externalRef", externalRef);
        }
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

    private void setStatus(Long itemId, String status) throws Exception {
        mockMvc.perform(put("/api/v1/work-items/" + itemId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", status))))
                .andExpect(status().isOk());
    }

    /** The migration exactly as Flyway V40 runs it: one JDBC connection, real mode. */
    private LabelDependencyMigration.Report runMigration() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            return new LabelDependencyMigration(conn, false).run();
        }
    }

    private LabelDependencyMigration.Report runDryRun() throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            return new LabelDependencyMigration(conn, true).run();
        }
    }

    private int edgeCount(Long from, Long to) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM work_item_dependencies WHERE work_item_id = ?"
                        + " AND depends_on_item_id = ?",
                Integer.class, from, to);
        return n == null ? 0 : n;
    }

    private int totalEdges() {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM work_item_dependencies", Integer.class);
        return n == null ? 0 : n;
    }

    // ── 1. Existing after: labels become native edges (id ref AND externalRef) ──

    @Test
    @DisplayName("after:<id> aj after:<externalRef> sa prelozia na nativnu hranu")
    void afterLabelsBecomeNativeEdges() throws Exception {
        Long gate = createItem("WI236Mig gate", "GATE-236", null);
        Long byRef = createItem("WI236Mig waits by ref", null, List.of("after:GATE-236"));
        Long byId = createItem("WI236Mig waits by id", null, List.of("after:" + gate));

        LabelDependencyMigration.Report report = runMigration();

        assertThat(report.itemEdgesCreated()).isEqualTo(2);
        assertThat(edgeCount(byRef, gate)).isEqualTo(1);
        assertThat(edgeCount(byId, gate)).isEqualTo(1);
        assertThat(report.plan()).anyMatch(l -> l.startsWith("edge:"));
    }

    // ── 2. Idempotency: a second run adds nothing ─────────────────────────────

    @Test
    @DisplayName("druhy beh migracie neprida duplicitne hrany ani clenstva")
    void secondRunAddsNothing() throws Exception {
        Long gate = createItem("WI236Mig idem gate", "IDEM-236", List.of("campaign:alpha"));
        Long waiting = createItem("WI236Mig idem waiting", null,
                List.of("after:IDEM-236", "campaign:alpha", "after:campaign:beta"));

        runMigration();
        int edgesAfterFirst = totalEdges();
        int membershipsAfterFirst = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM campaign_items", Integer.class);
        int campaignDepsAfterFirst = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM campaign_dependencies", Integer.class);

        LabelDependencyMigration.Report second = runMigration();

        assertThat(second.itemEdgesCreated()).isZero();
        assertThat(second.membershipsCreated()).isZero();
        assertThat(second.campaignEdgesCreated()).isZero();
        assertThat(second.campaignsCreated()).isZero();
        assertThat(totalEdges()).isEqualTo(edgesAfterFirst);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM campaign_items", Integer.class))
                .isEqualTo(membershipsAfterFirst);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM campaign_dependencies", Integer.class))
                .isEqualTo(campaignDepsAfterFirst);
    }

    // ── 3. No label is lost: the 237 reorder keeps reading them ───────────────

    @Test
    @DisplayName("ziaden after:/queue: label sa migraciou nestrati (regresia 237 reorderu)")
    void labelsSurviveMigration() throws Exception {
        Long gate = createItem("WI236Mig keep gate", "KEEP-236", null);
        Long queued = createItem("WI236Mig keep queued", null,
                List.of("after:KEEP-236", "queue:" + plannerActorId + ":1", "campaign:keep-c"));
        String labelsBefore = workItemRepository.findById(queued).orElseThrow().getLabels();

        runMigration();

        String labelsAfter = workItemRepository.findById(queued).orElseThrow().getLabels();
        assertThat(labelsAfter).isEqualTo(labelsBefore);
        // and the native rows exist next to the labels, not instead of them
        assertThat(edgeCount(queued, gate)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM campaign_items ci JOIN campaigns c ON c.id = ci.campaign_id"
                        + " WHERE c.name = 'keep-c' AND ci.work_item_id = ?",
                Integer.class, queued)).isEqualTo(1);
    }

    // ── 4. A label cycle is not mechanically converted and stays refused ──────

    @Test
    @DisplayName("labelovy cyklus sa neprevedie mechanicky — hrana uzavierajuca cyklus nevznikne a 409 zostava")
    void labelCycleStaysRefused() throws Exception {
        Long a = createItem("WI236Mig cycle A", null, List.of("after:CYC-B"));
        Long b = createItem("WI236Mig cycle B", "CYC-B", List.of("after:" + a));

        LabelDependencyMigration.Report report = runMigration();

        // Exactly one of the two edges exists (the first by id order); the edge
        // that would close the cycle is refused, so the native graph stays
        // acyclic and startup can never be blocked by the migration.
        assertThat(totalEdges()).isEqualTo(1);
        assertThat(edgeCount(a, b)).isEqualTo(1);
        assertThat(edgeCount(b, a)).isZero();
        assertThat(report.skippedCycle()).isEqualTo(1);
        assertThat(report.plan()).anyMatch(l -> l.startsWith("cycle:"));

        // The cycle stays refused on the native surface too: the service guard
        // (409 DEPENDENCY_CYCLE) is untouched by the migration.
        mockMvc.perform(post("/api/v1/work-items/" + b + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("dependsOn", List.of(a)))))
                .andExpect(status().isConflict())
                .andExpect(content().string(
                        org.hamcrest.Matchers.containsString("DEPENDENCY_CYCLE")));

        // And the labels still gate the pair in the scan (nothing was lost).
        assertThat(workItemRepository.findById(b).orElseThrow().getLabels()).contains("after:" + a);
    }

    // ── 5. queue_next picks the same item before and after the migration ──────

    @Test
    @DisplayName("vyber me/next sa migraciou nezmeni — straz DEPENDENCY_BLOCKED souhlasi s labelom")
    void queueNextSelectionUnchanged() throws Exception {
        Long gate = createItem("WI236Mig q gate", "Q-236", null);
        Long blocked = createItem("WI236Mig q blocked", null,
                List.of("after:Q-236", "queue:" + plannerActorId + ":1"));
        Long free = createItem("WI236Mig q free", null, List.of("queue:" + plannerActorId + ":2"));
        setStatus(blocked, "ready"); // allowed before the migration: no native edge yet
        setStatus(free, "ready");

        Long pickedBefore = pickNext();
        assertThat(pickedBefore).isEqualTo(free); // position 1 skipped: after:Q-236 unmet

        runMigration();

        Long pickedAfter = pickNext();
        assertThat(pickedAfter).isEqualTo(free); // same selection — the edge mirrors the label

        // The native gate now agrees with what the label showed: claiming the
        // label-blocked item is refused with DEPENDENCY_BLOCKED naming the gate.
        mockMvc.perform(post("/api/v1/work-items/" + blocked + "/claim"))
                .andExpect(status().isConflict())
                .andExpect(content().string(
                        org.hamcrest.Matchers.containsString("DEPENDENCY_BLOCKED")));
    }

    private Long pickNext() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/projects/" + projectId + "/actors/me/next"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("item").get("id")
                .asLong();
    }

    // ── 6. campaign: → membership, after:campaign: → campaign dependency ──────

    @Test
    @DisplayName("campaign:<c> -> clenstvo, after:campaign:<c> -> zavyslost kampane; kampaň B sa uvolni po A")
    void campaignLabelsBecomeNative() throws Exception {
        Long wiki = createItem("WI236Mig wiki item", null,
                List.of("campaign:wiki4ai", "after:campaign:myhood"));
        createItem("WI236Mig myhood item", null, List.of("campaign:myhood"));
        // ready BEFORE the migration: after the translation the campaign gate
        // would refuse the transition itself — which is the point of 236.
        setStatus(wiki, "ready");

        LabelDependencyMigration.Report report = runMigration();
        assertThat(report.campaignsCreated()).isEqualTo(2);
        assertThat(report.membershipsCreated()).isEqualTo(2);
        assertThat(report.campaignEdgesCreated()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM campaign_dependencies cd"
                        + " JOIN campaigns a ON a.id = cd.campaign_id"
                        + " JOIN campaigns b ON b.id = cd.depends_on_campaign_id"
                        + " WHERE a.name = 'wiki4ai' AND b.name = 'myhood'",
                Integer.class)).isEqualTo(1);

        // The gate agrees with the label: while myhood is unfinished, the
        // wiki4ai member cannot be claimed (409 DEPENDENCY_BLOCKED).
        mockMvc.perform(post("/api/v1/work-items/" + wiki + "/claim"))
                .andExpect(status().isConflict())
                .andExpect(content().string(
                        org.hamcrest.Matchers.containsString("DEPENDENCY_BLOCKED")));

        // Finishing the myhood item releases the wiki4ai campaign by itself —
        // no release write anywhere (the card's "kampaň B sa sama uvoľní").
        // cancelled satisfies a dependency exactly like done (the shared
        // vocabulary of V34); done would additionally demand a result comment.
        Long myhoodItem = jdbcTemplate.queryForObject(
                "SELECT ci.work_item_id FROM campaign_items ci"
                        + " JOIN campaigns c ON c.id = ci.campaign_id WHERE c.name = 'myhood'",
                Long.class);
        setStatus(myhoodItem, "cancelled");
        mockMvc.perform(post("/api/v1/work-items/" + wiki + "/claim"))
                .andExpect(status().isOk());
    }

    // ── 7. dry-run: the card's "skript s dry-run výpisom" writes nothing ──────

    @Test
    @DisplayName("dry-run vypise plan a nenapise do databazy nic")
    void dryRunWritesNothing() throws Exception {
        Long gate = createItem("WI236Mig dry gate", "DRY-236", List.of("campaign:dry-c"));
        createItem("WI236Mig dry waiting", null, List.of("after:DRY-236", "after:campaign:dry-c"));

        LabelDependencyMigration.Report dry = runDryRun();

        // The dry-run listing names what WOULD be written; the database stays
        // empty — that is the card's "idempotentný skript s dry-run výpisom".
        assertThat(dry.plan()).anyMatch(l -> l.startsWith("edge:"));
        assertThat(dry.plan()).anyMatch(l -> l.startsWith("membership:"));
        assertThat(totalEdges()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM campaigns", Integer.class))
                .isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM campaign_items", Integer.class))
                .isZero();
        // and the real run over the same data then does write them
        LabelDependencyMigration.Report real = runMigration();
        assertThat(real.itemEdgesCreated()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM work_item_dependencies WHERE depends_on_item_id = ?",
                Integer.class, gate)).isEqualTo(1);
        assertThat(totalEdges()).isEqualTo(1);
    }

    // ── 8. unresolved after: gets no edge — the label stays the only gate ─────

    @Test
    @DisplayName("after:<ref> bez ciele nedostane hranu — label zostava a scan ho stale hlasi")
    void unresolvedRefGetsNoEdge() throws Exception {
        Long waiting = createItem("WI236Mig unresolved", null, List.of("after:MISSING-999"));

        LabelDependencyMigration.Report report = runMigration();

        assertThat(report.skippedUnresolved()).isEqualTo(1);
        assertThat(totalEdges()).isZero();
        assertThat(workItemRepository.findById(waiting).orElseThrow().getLabels())
                .contains("after:MISSING-999");
    }
}
