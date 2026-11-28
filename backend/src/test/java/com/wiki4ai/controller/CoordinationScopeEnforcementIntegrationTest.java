package com.wiki4ai.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ProjectCreateDTO;
import com.wiki4ai.dto.TokenCreateRequestDTO;
import com.wiki4ai.dto.WorkItemRequestDTO;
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
import com.wiki4ai.service.ApiTokenService;
import com.wiki4ai.service.ProjectService;
import com.wiki4ai.service.WorkItemService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-212: a token that says {@code read} has to mean {@code read} on the
 * coordination surface, not only on {@code /api/v1/tokens}.
 *
 * <p><b>What was reported.</b> On 2026-11-18 an agent token created with
 * {@code scopes: ["read"]} answered <b>201</b> to
 * {@code POST /api/v1/work-items/{id}/comments} and wrote two comments that no
 * endpoint can delete. The expectation was 403. The report is not only about
 * comments: a read-only credential that can write a {@code status}, {@code handoff}
 * or {@code blocker} comment can rewrite the coordination state of every agent that
 * reads that channel, and the damage is invisible because the channel is trusted.
 *
 * <p><b>Two gates, and they are independent.</b> This class deliberately separates
 * them, because a test that cannot tell them apart proves nothing:
 * <ol>
 *   <li><b>The scope gate</b> — {@code ApiTokenScopeAuthorizationManager}, decided in
 *   the filter chain. {@code read} answers GET and HEAD; every other method needs
 *   {@code write}; {@code admin} satisfies both. A denial here never reaches a
 *   controller, so {@code GlobalExceptionHandler} cannot shape its body and the
 *   reason is carried on the request by the manager and written by the
 *   {@code accessDeniedHandler} configured in {@code SecurityConfig}.</li>
 *   <li><b>The project-role gate</b> — {@code WorkItemService.requireProjectWrite},
 *   decided in the service. A token may carry {@code write} and still be refused,
 *   because the actor it acts as holds only {@code viewer} in this project.</li>
 * </ol>
 * A 403 from the first gate says "be issued a different token"; a 403 from the second
 * says "ask to be added to the project". The bodies differ on purpose and each test
 * asserts the body, not just the status: an assertion on 403 alone would pass even if
 * the wrong gate fired, and then the suite would keep passing after the scope gate was
 * removed.
 *
 * <p><b>Why the positive controls are part of the point.</b> Every refusal here is
 * paired with a call that must succeed — the same actor, same project, same endpoint,
 * a token that carries {@code write}. Without that pairing a fixture mistake (an
 * actor that is not a member at all, an item in the wrong project) would make every
 * negative assertion pass for the wrong reason, which is exactly how this bug stayed
 * open: the coordination endpoints had no scope test at all, so the only thing
 * protecting them was a test on a different controller.
 *
 * <p><b>Why the filter chain is switched on.</b> {@code @TestPropertySource} sets
 * {@code security.enabled=true}. With security disabled {@code SecurityConfig} answers
 * {@code anyRequest().permitAll()} and the manager is never consulted — a scope test
 * written in the ordinary coordination-test style (MockMvc with
 * {@code addFilters = false} and a hand-built {@code SecurityContext}) would therefore
 * assert nothing about scopes. Here the credential is a real hashed {@code w4a_} token
 * in an {@code Authorization} header, produced by {@code ApiTokenService}, so the
 * request travels the same path an agent's request does.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = "security.enabled=true")
class CoordinationScopeEnforcementIntegrationTest {

    /** Owns the project and the work item. Never the caller in these tests. */
    private static final String OWNER = "cse_owner";
    /** The human account the agent actors belong to; their tokens are minted by it. */
    private static final String AGENT_ACCOUNT = "cse_agent_account";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private ProjectActorRepository projectActorRepository;

    /**
     * {@code createProject} seeds a permission row for the owner, so this table is a
     * child of {@code projects} and has to be emptied before them — the order of
     * {@link #cleanState()} is not decoration.
     */
    @Autowired
    private ProjectPermissionRepository projectPermissionRepository;

    @Autowired
    private WorkItemRepository workItemRepository;

    @Autowired
    private ApiTokenRepository apiTokenRepository;

    @Autowired
    private ApiTokenService apiTokenService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private WorkItemService workItemService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private Long workerActorId;
    private Long viewerActorId;
    private Long projectId;
    private Long itemId;

    @BeforeEach
    void setUp() {
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(AGENT_ACCOUNT, Role.USER);

        // Two actors of the same account, differing only in their project role, so a
        // refusal for one of them cannot be explained by the account or the project.
        workerActorId = saveActor("cse-worker-agent", AGENT_ACCOUNT).getId();
        viewerActorId = saveActor("cse-viewer-agent", AGENT_ACCOUNT).getId();

        // A public project: a caller with no part in it is refused (403) rather than
        // told the item does not exist (404), which is what makes the role gate testable.
        projectId = projectService.createProject(
                ProjectCreateDTO.builder()
                        .name("CSE project")
                        .visibility(Project.VISIBILITY_PUBLIC)
                        .build(),
                OWNER).getId();

        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId).actorId(workerActorId)
                .role(ProjectActor.ROLE_WORKER).build());
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId).actorId(viewerActorId)
                .role(ProjectActor.ROLE_VIEWER).build());

        itemId = workItemService.createWorkItem(
                WorkItemRequestDTO.builder().projectId(projectId).title("CSE item").build(),
                OWNER).getId();
        // 'ready' so the claim call below is a legal target: an illegal transition would
        // answer 409 from the service and hide the 403 the scope gate is supposed to give.
        jdbcTemplate.update("UPDATE work_items SET status = 'ready' WHERE id = ?", itemId);
    }

    @AfterEach
    void tearDown() {
        cleanState();
    }

    /**
     * Children before parents. {@code work_item_comments} and {@code work_item_events}
     * are written by the positive controls, {@code api_tokens} rows hold the hashed
     * credentials minted per test, and {@code project_permissions} is a child of
     * {@code projects} — deleting a project that still has one is an FK violation, which
     * is why the order below is written out rather than left to the repositories.
     */
    private void cleanState() {
        jdbcTemplate.execute("DELETE FROM work_item_comments");
        // The class exercises POST /work-items/{id}/changes — every call here is refused
        // on purpose, but the endpoint writes to work_item_changes when it is not, and a
        // defensive delete of a table this class touches costs one statement and closes
        // the CleanupCoverageGuard contract for it (children before parents).
        jdbcTemplate.execute("DELETE FROM work_item_changes");
        jdbcTemplate.execute("DELETE FROM work_item_events");
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        apiTokenRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        jdbcTemplate.execute("DELETE FROM refresh_tokens");
        for (String username : List.of(OWNER, AGENT_ACCOUNT)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
        apiTokenService.clearValidationCache();
    }

    // ── Fixtures ───────────────────────────────────────────────────────────────

    private void saveUser(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        // A real encoded password: the account is used only as the owner of actors and
        // as the minter of their tokens, but the column is NOT NULL and a nonsense value
        // here would make the row unusable for anything else.
        user.setPassword("not-used-but-not-null");
        user.setRole(role);
        userRepository.save(user);
    }

    private Actor saveActor(String handle, String ownerUsername) {
        Actor actor = new Actor();
        actor.setHandle(handle);
        actor.setKind(Actor.KIND_AGENT);
        actor.setStatus(Actor.STATUS_ACTIVE);
        actor.setOwnerUserId(userIdOf(ownerUsername));
        return actorRepository.save(actor);
    }

    private Long userIdOf(String username) {
        return userRepository.findByUsername(username).orElseThrow().getId();
    }

    /**
     * Mint a real hashed {@code w4a_} token: hashed storage, scopes exactly as asked
     * for, bound to the given actor. The plaintext is returned once and is what the
     * {@code Authorization} header carries, so the filter resolves the same row an
     * agent's request would.
     */
    private String tokenWithScopes(List<String> scopes, Long actorId) {
        return apiTokenService.createToken(
                TokenCreateRequestDTO.builder()
                        .name("WIKI4AI-212 scope probe")
                        .scopes(scopes)
                        .actorId(actorId)
                        .build(),
                AGENT_ACCOUNT).getToken();
    }

    private String bearer(String plaintext) {
        return "Bearer " + plaintext;
    }

    // ── The scope gate ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("WIKI4AI-212: a read-only token is refused on every coordination mutation")
    class ReadOnlyTokenCannotMutateCoordination {

        @Test
        @DisplayName("the reported reproduction: POST comment is 403, not 201")
        void postCommentIsRefused() throws Exception {
            String readOnly = tokenWithScopes(List.of("read"), workerActorId);

            // The Jira report's exact call. It answered 201 and wrote comments that
            // cannot be deleted; the answer must be 403 and nothing may be written.
            mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                            .header("Authorization", bearer(readOnly))
                            .contentType("application/json")
                            .content(objectMapper.writeValueAsString(
                                    Map.of("kind", "note", "body", "written by a read-only token"))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("Forbidden"))
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("'write' scope")));

            assertThatNoCommentWasWritten();
        }

        @Test
        @DisplayName("claim, lease, state change and delete are all refused")
        void stateChangingCallsAreRefused() throws Exception {
            String readOnly = tokenWithScopes(List.of("read"), workerActorId);

            assertRefusedForMissingWriteScope(
                    post("/api/v1/work-items/" + itemId + "/claim")
                            .header("Authorization", bearer(readOnly)));
            assertRefusedForMissingWriteScope(
                    post("/api/v1/work-items/" + itemId + "/lease")
                            .header("Authorization", bearer(readOnly)));
            assertRefusedForMissingWriteScope(
                    put("/api/v1/work-items/" + itemId)
                            .header("Authorization", bearer(readOnly))
                            .contentType("application/json")
                            .content(objectMapper.writeValueAsString(Map.of("status", "running"))));
            assertRefusedForMissingWriteScope(
                    delete("/api/v1/work-items/" + itemId)
                            .header("Authorization", bearer(readOnly)));

            // The item is untouched: a refusal in the filter chain must not have the
            // side effect of a state change, and 'ready' is what it was created as.
            String status = jdbcTemplate.queryForObject(
                    "SELECT status FROM work_items WHERE id = ?", String.class, itemId);
            org.junit.jupiter.api.Assertions.assertEquals("ready", status);
            org.junit.jupiter.api.Assertions.assertNull(
                    jdbcTemplate.queryForObject(
                            "SELECT assignee_actor_id FROM work_items WHERE id = ?", Long.class, itemId),
                    "a refused claim may not leave an assignee behind");
        }

        @Test
        @DisplayName("inbox mark-seen and capacity reservation are refused too")
        void inboxAndCapacityMutationsAreRefused() throws Exception {
            String readOnly = tokenWithScopes(List.of("read"), workerActorId);

            // The key and the actor id do not have to exist: the decision is made before
            // any controller or repository is reached, which is also why these calls
            // cannot leak whether a resource exists to a credential that may not use it.
            assertRefusedForMissingWriteScope(
                    post("/api/v1/actors/" + workerActorId + "/inbox/mark-seen")
                            .header("Authorization", bearer(readOnly)));
            assertRefusedForMissingWriteScope(
                    post("/api/v1/resources/cse-gpu/reserve")
                            .header("Authorization", bearer(readOnly))
                            .contentType("application/json")
                            .content(objectMapper.writeValueAsString(Map.of("slots", 1))));
        }

        @Test
        @DisplayName("the change ledger is refused, and reading with the same token is not")
        void changesAreRefusedWhileReadsAreAllowed() throws Exception {
            String readOnly = tokenWithScopes(List.of("read"), workerActorId);

            assertRefusedForMissingWriteScope(
                    post("/api/v1/work-items/" + itemId + "/changes")
                            .header("Authorization", bearer(readOnly))
                            .contentType("application/json")
                            .content(objectMapper.writeValueAsString(
                                    Map.of("branch", "cse-branch", "title", "a change"))));

            // read answers GET and HEAD. If this stopped passing, the gate would have
            // become "write for everything" and every monitoring agent would be locked
            // out — a different bug, and one a suite that only asserts refusals hides.
            mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments")
                            .header("Authorization", bearer(readOnly)))
                    .andExpect(status().isOk());
            mockMvc.perform(get("/api/v1/work-items/" + itemId)
                            .header("Authorization", bearer(readOnly)))
                    .andExpect(status().isOk());
        }

        private void assertRefusedForMissingWriteScope(MockHttpServletRequestBuilder request)
                throws Exception {
            mockMvc.perform(request)
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("Forbidden"))
                    // The body has to name the missing scope. A bare 403 cannot be told
                    // apart from a missing project grant, and the two have different
                    // remedies: be issued another token, versus be added to the project.
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("'write' scope")));
        }
    }

    // ── The positive control for the scope gate ────────────────────────────────

    @Nested
    @DisplayName("the same actor and project, with write scope, gets through the same door")
    class WriteScopeGetsThrough {

        @Test
        @DisplayName("the comment a read-only token was refused, a write token writes")
        void writeScopePostsTheComment() throws Exception {
            String writeOnly = tokenWithScopes(List.of("write"), workerActorId);

            mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                            .header("Authorization", bearer(writeOnly))
                            .contentType("application/json")
                            .content(objectMapper.writeValueAsString(
                                    Map.of("kind", "note", "body", "written by a write-scope token"))))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.authorActorId").value(workerActorId));
        }

        @Test
        @DisplayName("write does not imply read: the same token cannot GET")
        void writeScopeDoesNotGrantRead() throws Exception {
            // Asserted in both directions so nobody quietly widens the rule later. The
            // Jira report is about a read token that could write; the mirror image — a
            // write token that could also read everything — would be a second bug that
            // the same one-directional test would miss.
            String writeOnly = tokenWithScopes(List.of("write"), workerActorId);

            mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments")
                            .header("Authorization", bearer(writeOnly)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString("'read' scope")));
        }
    }

    // ── The second, independent gate ──────────────────────────────────────────

    @Nested
    @DisplayName("the project role is a second gate: viewer may read, not write")
    class ProjectRoleIsTheSecondGate {

        @Test
        @DisplayName("write scope plus viewer role is still refused, naming the role")
        void viewerRoleCannotComment() throws Exception {
            String readWrite = tokenWithScopes(List.of("read", "write"), viewerActorId);

            mockMvc.perform(post("/api/v1/work-items/" + itemId + "/comments")
                            .header("Authorization", bearer(readWrite))
                            .contentType("application/json")
                            .content(objectMapper.writeValueAsString(
                                    Map.of("kind", "note", "body", "viewer trying to write"))))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("Forbidden"))
                    // Not the scope sentence: this refusal comes from the service, and
                    // it says which role is missing. That is how the two gates stay
                    // distinguishable from the outside.
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString(ProjectActor.ROLE_WORKER)));

            assertThatNoCommentWasWritten();
        }

        @Test
        @DisplayName("a viewer is refused the thread itself — WIKI4AI-148's rule, not the one the report proposed")
        void viewerRoleCannotReadTheThreadEither() throws Exception {
            // WIKI4AI-212 proposed "for the viewer role allow only GET". The rule that
            // actually shipped — requireCommentAccess and its sibling
            // requireEventTimelineAccess — is stricter: a comment thread is
            // actor-attributed history, so reading it asks for the same 'worker' as
            // writing it. Widening read access is not a fix for a write hole, so it is
            // not done here; the divergence is raised on WI 6 and this test pins what
            // the code does today, so that whichever way the answer goes the change is
            // a deliberate commit with a test that moved, not a silent drift.
            String readWrite = tokenWithScopes(List.of("read", "write"), viewerActorId);

            mockMvc.perform(get("/api/v1/work-items/" + itemId + "/comments")
                            .header("Authorization", bearer(readWrite)))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message")
                            .value(org.hamcrest.Matchers.containsString(ProjectActor.ROLE_WORKER)));

            // The item itself stays readable: the stricter rule guards actor-attributed
            // history, not the existence of the item.
            mockMvc.perform(get("/api/v1/work-items/" + itemId)
                            .header("Authorization", bearer(readWrite)))
                    .andExpect(status().isOk());
        }
    }

    /**
     * A refusal that writes is not a refusal. The reported bug was a 201 that left two
     * undeletable comments behind, so every negative test here is checked against the
     * table rather than only against the status code.
     */
    private void assertThatNoCommentWasWritten() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM work_item_comments WHERE work_item_id = ?", Integer.class, itemId);
        org.junit.jupiter.api.Assertions.assertEquals(
                0, count == null ? 0 : count, "a refused write must leave no comment behind");
    }
}
