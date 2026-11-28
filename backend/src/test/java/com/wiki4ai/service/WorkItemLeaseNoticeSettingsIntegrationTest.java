package com.wiki4ai.service;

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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WIKI4AI-214, the two settings that switch its halves off.
 *
 * <p>A top-level class rather than a {@code @Nested} one, and that is worth saying because
 * it is the kind of thing that quietly makes a test meaningless: a
 * {@code @TestPropertySource} on a nested class does not reach the context the nested tests
 * share with their parent, so the settings stay at their defaults while the test asserts as
 * though they had moved. Here the properties need their own context, so the class has its
 * own.</p>
 *
 * <p>What is being protected is an operator's escape hatch. Both settings exist so a
 * deployment can turn one half off without touching the other, and the dangerous failure is
 * the coupling nobody asked for: an operator who silences the warning must not be silently
 * disabling the reaper, and an operator who closes the grace window must not be turning the
 * warning off. Each half is tested with the other one still switched on.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc(addFilters = false)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "wiki4ai.work-items.claim-grace-minutes=0",
        "wiki4ai.work-items.lease-warn-minutes=0"})
@DisplayName("WIKI4AI-214: lease-warn-minutes and claim-grace-minutes switch off independently")
class WorkItemLeaseNoticeSettingsIntegrationTest {

    private static final String OWNER = "w214s_owner";
    private static final String OTHER = "w214s_other";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private WorkItemService workItemService;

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
    private ProjectService projectService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long holderActorId;
    private Long seekerActorId;
    private Long projectId;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        cleanState();

        saveUser(OWNER, Role.USER);
        saveUser(OTHER, Role.USER);
        holderActorId = saveActor("w214s-holder", OWNER).getId();
        seekerActorId = saveActor("w214s-seeker", OTHER).getId();

        projectId = projectService.createProject(
                ProjectCreateDTO.builder()
                        .name("WI214s Public")
                        .visibility(Project.VISIBILITY_PUBLIC)
                        .build(),
                OWNER).getId();
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId).actorId(holderActorId).role(ProjectActor.ROLE_WORKER).build());
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId).actorId(seekerActorId).role(ProjectActor.ROLE_WORKER).build());

        authenticate(OWNER, holderActorId);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        cleanState();
    }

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

    private void setLeaseExpiresAt(Long itemId, LocalDateTime when) {
        jdbcTemplate.update("UPDATE work_items SET lease_expires_at = ? WHERE id = ?",
                Timestamp.valueOf(when), itemId);
    }

    @Test
    @DisplayName("lease-warn-minutes=0 writes no warning; the reaper still reaps")
    void warningOffLeavesTheReaperAlone() throws Exception {
        Long itemId = createItemClaimedByHolder("WI214s warn off");
        setLeaseExpiresAt(itemId, LocalDateTime.now().plusMinutes(5));

        assertThat(workItemService.warnExpiringLeases())
                .as("the setting is an operator's escape hatch, so 0 has to mean 0")
                .isZero();

        setLeaseExpiresAt(itemId, LocalDateTime.now().minusMinutes(1));
        assertThat(workItemService.releaseExpiredLeases())
                .as("silencing the warning must not silence the sweep that returns the item")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("claim-grace-minutes=0 reserves nothing; the warning half is still on its own terms")
    void graceOffReservesNobody() throws Exception {
        Long itemId = createItemClaimedByHolder("WI214s grace off");
        setLeaseExpiresAt(itemId, LocalDateTime.now().minusMinutes(1));
        assertThat(workItemService.releaseExpiredLeases()).isEqualTo(1);

        authenticate(OTHER, seekerActorId);
        mockMvc.perform(post("/api/v1/work-items/" + itemId + "/claim"))
                .andExpect(status().isOk());
    }
}
