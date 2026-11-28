package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ActorWakeConfigRequestDTO;
import com.wiki4ai.dto.WorkItemCommentRequestDTO;
import com.wiki4ai.dto.WorkItemRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.ActorWakeConfig;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.model.WakeDelivery;
import com.wiki4ai.model.WorkItem;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ActorWakeConfigRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectPermissionRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import com.wiki4ai.repository.WakeDeliveryRepository;
import com.wiki4ai.repository.WorkItemRepository;
import com.wiki4ai.service.wake.DeliveryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WIKI4AI-218: waking an idle agent from its inbox.
 *
 * <p>The card's acceptance is two sentences and both are tested literally: a comment
 * addressed to an idle actor produces a wake, and five comments produce <b>one</b>
 * wake. Everything else here protects the two ways this feature could do harm:
 * waking on things nobody asked about (the policy), and losing what arrived while
 * the window was closed (the cursor is left where it was).</p>
 *
 * <p>The scheduler itself is off in the test profile; these tests drive one pass
 * through {@link WakeService#tick()}, which is what the scheduler calls.</p>
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(WakeServiceIntegrationTest.StubAdapters.class)
@DisplayName("WIKI4AI-218: wake an idle agent")
class WakeServiceIntegrationTest {

    private static final String OWNER = "wake-owner";
    private static final String STRANGER = "wake-stranger";
    private static final String HANDLE = "wake-idle-agent";
    /** A comment must be attributed to an actor, so the owner has a human one. */
    private static final String HUMAN_HANDLE = "wake-owner-human";

    @Autowired private WakeService wakeService;
    @Autowired private WorkItemService workItemService;
    @Autowired private WorkItemCommentService commentService;
    @Autowired private ProjectRepository projectRepository;
    @Autowired private ProjectActorRepository projectActorRepository;
    @Autowired private ProjectPermissionRepository projectPermissionRepository;
    @Autowired private WorkItemRepository workItemRepository;
    @Autowired private ActorRepository actorRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private ActorWakeConfigRepository wakeConfigRepository;
    @Autowired private WakeDeliveryRepository wakeDeliveryRepository;
    @Autowired private ObjectMapper objectMapper;

    private Long projectId;
    private Long actorId;

    /** Records what each stub adapter was asked to deliver, keyed by adapter type. */
    @TestConfiguration
    static class StubAdapters {

        final Map<String, List<DeliveryAdapter.WakeMessage>> sentByType = new ConcurrentHashMap<>();

        @Bean
        DeliveryAdapter stubAdapterA() {
            return recording("wake-a", sentByType);
        }

        @Bean
        DeliveryAdapter stubAdapterB() {
            return recording("wake-b", sentByType);
        }

        private static DeliveryAdapter recording(
                String type, Map<String, List<DeliveryAdapter.WakeMessage>> sink) {
            return new DeliveryAdapter() {
                @Override
                public String type() {
                    return type;
                }

                @Override
                public DeliveryResult deliver(ActorWakeConfig config, WakeMessage message) {
                    sink.computeIfAbsent(type, k -> new ArrayList<>()).add(message);
                    return new DeliveryResult(WakeDelivery.OUTCOME_SENT, "stub");
                }
            };
        }
    }

    @Autowired private StubAdapters stubAdapters;

    @BeforeEach
    void setUp() {
        cleanState();
        // The stub adapters are one singleton for the whole class; without this the
        // second test would see the first test's messages and count them as its own.
        stubAdapters.sentByType.clear();
        saveUser(OWNER, Role.USER);
        saveUser(STRANGER, Role.USER);
        actorId = saveActor(HANDLE, OWNER, Actor.KIND_AGENT).getId();
        Long humanActorId = saveActor(HUMAN_HANDLE, OWNER, Actor.KIND_HUMAN).getId();
        projectId = createProject("Wake Public", OWNER);
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId).actorId(actorId).role(ProjectActor.ROLE_WORKER).build());
        projectActorRepository.save(ProjectActor.builder()
                .projectId(projectId).actorId(humanActorId).role(ProjectActor.ROLE_WORKER).build());
        configureWake("wake-a", "http://stub.invalid/wake", 10, null);
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        cleanState();
    }

    private void cleanState() {
        wakeDeliveryRepository.deleteAll();
        wakeConfigRepository.deleteAll();
        workItemRepository.deleteAll();
        projectActorRepository.deleteAll();
        projectPermissionRepository.deleteAll();
        actorRepository.deleteAll();
        projectRepository.deleteAll();
        for (String username : List.of(OWNER, STRANGER)) {
            userRepository.findByUsername(username).ifPresent(userRepository::delete);
        }
    }

    // ── fixtures ────────────────────────────────────────────────────────────────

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

    private Long createProject(String name, String owner) {
        // A bare Project row is enough for the inbox; no ProjectService round-trip.
        return projectRepository.save(newProject(name, owner)).getId();
    }

    private Project newProject(String name, String owner) {
        Project project = new Project();
        project.setName(name);
        project.setSlug(name.toLowerCase().replace(' ', '-'));
        project.setVisibility(Project.VISIBILITY_PUBLIC);
        project.setOwner(userRepository.findByUsername(owner).orElseThrow());
        return project;
    }

    /** A work item the actor holds — that is what puts its comments in the actor's inbox. */
    private Long holdWorkItem(String title) {
        Long createdId = workItemService.createWorkItem(
                WorkItemRequestDTO.builder().projectId(projectId).title(title).build(), OWNER).getId();
        WorkItem item = workItemRepository.findById(createdId).orElseThrow();
        item.setStatus(WorkItem.STATUS_RUNNING);
        item.setAssigneeActorId(actorId);
        return workItemRepository.save(item).getId();
    }

    private void comment(Long workItemId, String kind, String body, Map<String, Object> payload) {
        WorkItemCommentRequestDTO dto = new WorkItemCommentRequestDTO();
        dto.setKind(kind);
        dto.setBody(body);
        dto.setPayload(payload);
        commentService.create(workItemId, dto, OWNER);
    }

    private void configureWake(String adapterType, String url, int windowMinutes, String secret) {
        ActorWakeConfigRequestDTO dto = new ActorWakeConfigRequestDTO();
        dto.setAdapterType(adapterType);
        dto.setUrlTemplate(url);
        dto.setWindowMinutes(windowMinutes);
        dto.setSecret(secret);
        wakeService.configure(HANDLE, dto, OWNER);
    }

    private List<WakeDelivery> log() {
        return wakeDeliveryRepository.findByActorIdAndCreatedAtAfterOrderByIdAsc(
                actorId, java.time.LocalDateTime.now().minusMinutes(5));
    }

    // ── the card's acceptance ───────────────────────────────────────────────────

    @Test
    @DisplayName("a blocker on an item I hold wakes me")
    void blockerCommentWakesTheIdleActor() {
        Long item = holdWorkItem("Wake me");
        comment(item, "blocker", "potrebujem odpoveď", Map.of("blocking", "čakám odpoveď", "needs_human", true));

        assertEquals(1, wakeService.tick());

        List<DeliveryAdapter.WakeMessage> messages = stubAdapters.sentByType.get("wake-a");
        assertNotNull(messages);
        assertEquals(1, messages.size());
        assertTrue(messages.get(0).text().contains("wiki4ai"),
                "the prompt must say where the news came from: " + messages.get(0).text());
        assertTrue(messages.get(0).text().contains("prečítaj inbox"),
                "the prompt must tell the agent what to do: " + messages.get(0).text());
        assertEquals(1, messages.get(0).entryCount());
        assertEquals("comment", messages.get(0).streams());
    }

    @Test
    @DisplayName("five comments in one minute produce one wake")
    void fiveCommentsProduceOneWake() {
        Long item = holdWorkItem("Five comments");
        for (int i = 1; i <= 5; i++) {
            comment(item, "blocker", "komentár " + i, Map.of("blocking", "x", "needs_human", true));
        }

        assertEquals(1, wakeService.tick());
        assertEquals(1, stubAdapters.sentByType.get("wake-a").size());
        assertEquals(5, stubAdapters.sentByType.get("wake-a").get(0).entryCount(),
                "one prompt must cover all five, or the agent cannot know how much arrived");

        // A second pass immediately after must not send again: the window is what the
        // card's "max 1 wake per 10 minutes" means in practice.
        assertEquals(0, wakeService.tick());
        assertEquals(1, stubAdapters.sentByType.get("wake-a").size());
    }

    @Test
    @DisplayName("a handoff addressed to me wakes me")
    void handoffAddressedToMeWakes() {
        // A handoff on an item I already hold arrives in the comment stream with kind
        // 'handoff'; one on somebody else's item arrives in the mention stream. Both
        // are in the card's trigger set, so the wake does not care which one it got.
        Long item = holdWorkItem("Handoff");
        comment(item, "handoff", "ďalší krok je tvoj", Map.of("to_handle", HANDLE, "context", "test"));

        assertEquals(1, wakeService.tick());
        assertEquals(1, stubAdapters.sentByType.get("wake-a").size());
    }

    @Test
    @DisplayName("a status comment does not wake me")
    void statusCommentDoesNotWake() {
        Long item = holdWorkItem("Status only");
        comment(item, "status", "posunuté do review", null);

        assertEquals(0, wakeService.tick());
        assertTrue(stubAdapters.sentByType.getOrDefault("wake-a", List.of()).isEmpty());
        // The cursor still moved: an entry nobody wakes for must not be re-read forever.
        assertNotNull(wakeConfigRepository.findByActorId(actorId).orElseThrow().getLastCursor());
    }

    @Test
    @DisplayName("what arrived inside the window is kept, not dropped")
    void coalescingLeavesTheCursorWhereItWas() {
        Long item = holdWorkItem("Coalescing");
        comment(item, "blocker", "prvá", Map.of("blocking", "x", "needs_human", true));
        assertEquals(1, wakeService.tick());
        String cursorAfterFirstWake = wakeConfigRepository.findByActorId(actorId).orElseThrow().getLastCursor();

        comment(item, "blocker", "druhá v okne", Map.of("blocking", "x", "needs_human", true));
        assertEquals(0, wakeService.tick());

        ActorWakeConfig config = wakeConfigRepository.findByActorId(actorId).orElseThrow();
        assertEquals(cursorAfterFirstWake, config.getLastCursor(),
                "advancing the cursor while the window is closed would lose the comment");

        List<WakeDelivery> rows = log();
        assertEquals(2, rows.size());
        assertEquals(WakeDelivery.OUTCOME_SENT, rows.get(0).getOutcome());
        assertEquals(WakeDelivery.OUTCOME_COALESCED, rows.get(1).getOutcome());
        assertEquals(1, rows.get(1).getEntryCount());
    }

    @Test
    @DisplayName("switching adapter is a configuration change and nothing else")
    void switchingAdapterIsConfigOnly() {
        Long item = holdWorkItem("Adapter A");
        comment(item, "blocker", "pre A", Map.of("blocking", "x", "needs_human", true));
        assertEquals(1, wakeService.tick());
        assertEquals(1, stubAdapters.sentByType.get("wake-a").size());

        // The card's acceptance for 225: A → B by config. The delivery rows are cleared
        // so the window does not interfere with what is being measured.
        wakeDeliveryRepository.deleteAll();
        configureWake("wake-b", "http://stub.invalid/other", 10, null);

        comment(item, "blocker", "pre B", Map.of("blocking", "x", "needs_human", true));
        assertEquals(1, wakeService.tick());
        assertEquals(1, stubAdapters.sentByType.get("wake-b").size());
        assertEquals(1, stubAdapters.sentByType.get("wake-a").size(),
                "adapter A must not receive anything after the switch");
    }

    // ── configuration rules ─────────────────────────────────────────────────────

    @Test
    @DisplayName("an unknown adapter type is refused and names the adapters that exist")
    void unknownAdapterTypeIsRejected() {
        ActorWakeConfigRequestDTO dto = new ActorWakeConfigRequestDTO();
        dto.setAdapterType("carrier-pigeon");
        dto.setUrlTemplate("http://stub.invalid/pigeon");

        BadRequestException error = assertThrows(BadRequestException.class,
                () -> wakeService.configure(HANDLE, dto, OWNER));
        assertTrue(error.getMessage().contains("carrier-pigeon"));
        assertTrue(error.getMessage().contains("wake-a"),
                "the error must list what can be used: " + error.getMessage());
    }

    @Test
    @DisplayName("the secret is write-only")
    void secretIsNeverReturned() throws Exception {
        configureWake("wake-a", "http://stub.invalid/wake", 10, "super-secret-value");

        var config = wakeService.getConfig(HANDLE, OWNER);
        assertTrue(config.isSecretSet());
        String json = objectMapper.writeValueAsString(config);
        assertFalse(json.contains("super-secret-value"), "the secret must not be on the wire");
        assertFalse(json.contains("\"secret\""), "there must be no secret field to read back: " + json);
    }

    @Test
    @DisplayName("someone else cannot configure my actor's wake")
    void strangerCannotConfigure() {
        ActorWakeConfigRequestDTO dto = new ActorWakeConfigRequestDTO();
        dto.setAdapterType("wake-a");
        dto.setUrlTemplate("http://stub.invalid/evil");

        assertThrows(AccessDeniedException.class, () -> wakeService.configure(HANDLE, dto, STRANGER));
        assertTrue(wakeConfigRepository.findByActorId(actorId).isPresent(),
                "a refused write must leave the configuration untouched");
    }

    @Test
    @DisplayName("a policy can be narrowed to what an actor cares about")
    void policyNarrowsTheTriggerSet() {
        configureWake("wake-a", "http://stub.invalid/wake", 10, null);
        ActorWakeConfigRequestDTO dto = new ActorWakeConfigRequestDTO();
        dto.setAdapterType("wake-a");
        dto.setUrlTemplate("http://stub.invalid/wake");
        dto.setPolicyKinds("MENTION, handoff");
        wakeService.configure(HANDLE, dto, OWNER);

        Long item = holdWorkItem("Policy");
        comment(item, "blocker", "toto nevzbudí", Map.of("blocking", "x", "needs_human", true));
        assertEquals(0, wakeService.tick());

        comment(item, "handoff", "toto vzbudí", Map.of("to_handle", HANDLE, "context", "test"));
        assertEquals(1, wakeService.tick());
    }

    @Test
    @DisplayName("a disabled configuration is not ticked")
    void disabledConfigNeverWakes() {
        Long item = holdWorkItem("Disabled");
        ActorWakeConfig config = wakeConfigRepository.findByActorId(actorId).orElseThrow();
        config.setEnabled(false);
        wakeConfigRepository.save(config);

        comment(item, "blocker", "nikto nepočúva", Map.of("blocking", "x", "needs_human", true));
        assertEquals(0, wakeService.tick());
        assertTrue(wakeDeliveryRepository.findByActorIdAndCreatedAtAfterOrderByIdAsc(
                actorId, java.time.LocalDateTime.now().minusMinutes(5)).isEmpty());
    }
}
