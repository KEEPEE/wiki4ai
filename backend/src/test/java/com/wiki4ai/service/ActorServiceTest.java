package com.wiki4ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wiki4ai.dto.ActorCreateDTO;
import com.wiki4ai.dto.ActorDTO;
import com.wiki4ai.dto.ActorHeartbeatDTO;
import com.wiki4ai.dto.ActorUpdateDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Project;
import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.ProjectActorRepository;
import com.wiki4ai.repository.ProjectRepository;
import com.wiki4ai.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Integration tests for ActorService against a real database (H2, WIKI4AI-131).
 * <p>
 * Uses @SpringBootTest with the test profile: Flyway is disabled and the schema
 * is created by Hibernate from the entities, so the V15 migration itself is not
 * exercised here (the pipeline verifies it on dev against Postgres).
 */
@SpringBootTest
@ActiveProfiles("test")
class ActorServiceTest {

    private static final String ADMIN = "actor_admin";
    private static final String ALICE = "actor_alice";
    private static final String BOB = "actor_bob";

    @Autowired
    private ActorService actorService;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    /** The context's own mapper: the shape an HTTP caller actually sees, not a bare one. */
    @Autowired
    private ObjectMapper objectMapper;

    /** WIKI4AI-224: the projectId filter reads membership from these two tables. */
    @Autowired
    private ProjectActorRepository projectActorRepository;

    @Autowired
    private ProjectRepository projectRepository;

    private Long adminId;
    private Long aliceId;
    private Long bobId;

    @BeforeEach
    void setUp() {
        // Clean up state from previous tests (the H2 "testdb" is shared across contexts).
        actorRepository.deleteAll();
        for (String name : List.of(ADMIN, ALICE, BOB)) {
            userRepository.findByUsername(name).ifPresent(userRepository::delete);
        }

        adminId = saveUser(ADMIN, Role.ADMIN).getId();
        aliceId = saveUser(ALICE, Role.USER).getId();
        bobId = saveUser(BOB, Role.USER).getId();
    }

    private User saveUser(String username, Role role) {
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(role);
        return userRepository.save(user);
    }

    private ActorCreateDTO createDto(String handle, String kind, String status) {
        return ActorCreateDTO.builder()
                .handle(handle)
                .kind(kind)
                .status(status)
                .build();
    }

    // ── CRUD ──────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("Actor CRUD")
    class CrudTests {

        @Test
        @DisplayName("Creates an actor with defaults (kind=agent, status=active)")
        void shouldCreateActorWithDefaults() {
            ActorDTO created = actorService.createActor(
                    ActorCreateDTO.builder().handle("agent-coder").build(), ALICE);

            assertThat(created.getId()).isNotNull();
            assertThat(created.getHandle()).isEqualTo("agent-coder");
            assertThat(created.getKind()).isEqualTo(Actor.KIND_AGENT);
            assertThat(created.getStatus()).isEqualTo(Actor.STATUS_ACTIVE);
            assertThat(created.getOwnerUserId()).isEqualTo(aliceId);
            assertThat(created.getCreatedAt()).isNotNull();
            assertThat(created.getUpdatedAt()).isNotNull();
            assertThat(created.getLastSeenAt()).isNull();
        }

        @Test
        @DisplayName("Creates a fully specified actor and stores every field")
        void shouldCreateFullySpecifiedActor() {
            ActorDTO created = actorService.createActor(ActorCreateDTO.builder()
                    .handle("svc-backup")
                    .displayName("Nightly backup service")
                    .kind("service")
                    .systemLabel("wiki4ai-backup")
                    .capabilities("restic,s3")
                    .webhookUrl("https://example.local/hooks/backup")
                    .status("paused")
                    .build(), ALICE);

            assertThat(created.getDisplayName()).isEqualTo("Nightly backup service");
            assertThat(created.getKind()).isEqualTo(Actor.KIND_SERVICE);
            assertThat(created.getSystemLabel()).isEqualTo("wiki4ai-backup");
            assertThat(created.getCapabilities()).isEqualTo("restic,s3");
            assertThat(created.getWebhookUrl()).isEqualTo("https://example.local/hooks/backup");
            assertThat(created.getStatus()).isEqualTo(Actor.STATUS_PAUSED);

            Actor stored = actorRepository.findById(created.getId()).orElseThrow();
            assertThat(stored.getHandle()).isEqualTo("svc-backup");
            assertThat(stored.getOwnerUserId()).isEqualTo(aliceId);
        }

        @Test
        @DisplayName("Reads an actor by id")
        void shouldGetActorById() {
            ActorDTO created = actorService.createActor(createDto("agent-coder", null, null), ALICE);

            ActorDTO fetched = actorService.getActor(created.getId(), BOB);

            assertThat(fetched.getId()).isEqualTo(created.getId());
            assertThat(fetched.getHandle()).isEqualTo("agent-coder");
            // The registry is shared: another user can read it.
            assertThat(fetched.getOwnerUserId()).isEqualTo(aliceId);
        }

        @Test
        @DisplayName("Throws 404 for an unknown actor id")
        void shouldThrowForUnknownId() {
            assertThatThrownBy(() -> actorService.getActor(999_999L, ALICE))
                    .isInstanceOf(EntityNotFoundException.class)
                    .hasMessageContaining("999999");
        }

        @Test
        @DisplayName("Lists actors ordered by handle")
        void shouldListActorsOrderedByHandle() {
            actorService.createActor(createDto("zeta-agent", null, null), ALICE);
            actorService.createActor(createDto("alpha-agent", null, null), BOB);

            List<ActorDTO> all = actorService.listActors(null, null, ALICE);

            assertThat(all).extracting(ActorDTO::getHandle)
                    .containsExactly("alpha-agent", "zeta-agent");
        }

        @Test
        @DisplayName("Filters the list by status")
        void shouldFilterListByStatus() {
            actorService.createActor(createDto("active-one", null, "active"), ALICE);
            actorService.createActor(createDto("paused-one", null, "paused"), ALICE);

            List<ActorDTO> paused = actorService.listActors("PAUSED", null, BOB);

            assertThat(paused).extracting(ActorDTO::getHandle).containsExactly("paused-one");
        }

        @Test
        @DisplayName("Updates an actor (PATCH-like: only provided fields change)")
        void shouldUpdateOnlyProvidedFields() {
            ActorDTO created = actorService.createActor(ActorCreateDTO.builder()
                    .handle("agent-coder")
                    .displayName("Coder agent")
                    .capabilities("java")
                    .build(), ALICE);

            ActorDTO updated = actorService.updateActor(created.getId(), ActorUpdateDTO.builder()
                    .status("paused")
                    .lastSeenAt(LocalDateTime.of(2026, 9, 15, 10, 0))
                    .build(), ALICE);

            assertThat(updated.getStatus()).isEqualTo(Actor.STATUS_PAUSED);
            assertThat(updated.getLastSeenAt()).isEqualTo(LocalDateTime.of(2026, 9, 15, 10, 0));
            // Untouched fields keep their values.
            assertThat(updated.getDisplayName()).isEqualTo("Coder agent");
            assertThat(updated.getCapabilities()).isEqualTo("java");
            assertThat(updated.getKind()).isEqualTo(Actor.KIND_AGENT);
            assertThat(updated.getOwnerUserId()).isEqualTo(aliceId);
        }

        @Test
        @DisplayName("Renaming an actor to a free handle works")
        void shouldRenameActor() {
            ActorDTO created = actorService.createActor(createDto("old-handle", null, null), ALICE);

            ActorDTO updated = actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().handle("NEW-HANDLE").build(), ALICE);

            assertThat(updated.getHandle()).isEqualTo("new-handle");
            assertThat(actorRepository.findByHandle("new-handle")).isPresent();
            assertThat(actorRepository.findByHandle("old-handle")).isEmpty();
        }

        @Test
        @DisplayName("Keeping the same handle in an update is not a conflict")
        void shouldAllowUnchangedHandleOnUpdate() {
            ActorDTO created = actorService.createActor(createDto("agent-coder", null, null), ALICE);

            ActorDTO updated = actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().handle("agent-coder").displayName("Renamed").build(), ALICE);

            assertThat(updated.getHandle()).isEqualTo("agent-coder");
            assertThat(updated.getDisplayName()).isEqualTo("Renamed");
        }

        @Test
        @DisplayName("Deletes an actor")
        void shouldDeleteActor() {
            ActorDTO created = actorService.createActor(createDto("agent-coder", null, null), ALICE);

            actorService.deleteActor(created.getId(), ALICE);

            assertThat(actorRepository.findById(created.getId())).isEmpty();
            assertThat(actorService.listActors(null, null, ALICE)).isEmpty();
        }

        @Test
        @DisplayName("Deleting an unknown actor throws 404")
        void shouldThrowOnUnknownDelete() {
            assertThatThrownBy(() -> actorService.deleteActor(999_999L, ALICE))
                    .isInstanceOf(EntityNotFoundException.class);
        }
    }

    // ── Handle uniqueness (409) ───────────────────────────────────────────────

    @Nested
    @DisplayName("Handle uniqueness")
    class UniquenessTests {

        @Test
        @DisplayName("A duplicate handle is rejected with a conflict error")
        void shouldRejectDuplicateHandle() {
            actorService.createActor(createDto("agent-coder", null, null), ALICE);

            assertThatThrownBy(() -> actorService.createActor(createDto("agent-coder", null, null), BOB))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("agent-coder");

            assertThat(actorRepository.count()).isEqualTo(1);
        }

        @Test
        @DisplayName("Handle comparison is case-insensitive (normalized to lowercase)")
        void shouldRejectDuplicateHandleIgnoringCase() {
            actorService.createActor(createDto("Agent-Coder", null, null), ALICE);

            assertThatThrownBy(() -> actorService.createActor(createDto("AGENT-CODER", null, null), BOB))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("agent-coder");

            // The stored handle is the normalized one.
            assertThat(actorRepository.findByHandle("agent-coder")).isPresent();
        }

        @Test
        @DisplayName("Updating to a handle owned by another actor is a conflict")
        void shouldRejectUpdateToTakenHandle() {
            actorService.createActor(createDto("taken-handle", null, null), BOB);
            ActorDTO mine = actorService.createActor(createDto("my-handle", null, null), ALICE);

            assertThatThrownBy(() -> actorService.updateActor(mine.getId(),
                    ActorUpdateDTO.builder().handle("taken-handle").build(), ALICE))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("taken-handle");

            assertThat(actorService.getActor(mine.getId(), ALICE).getHandle()).isEqualTo("my-handle");
        }

        @Test
        @DisplayName("A deleted handle becomes available again")
        void shouldFreeHandleAfterDelete() {
            ActorDTO created = actorService.createActor(createDto("agent-coder", null, null), ALICE);
            actorService.deleteActor(created.getId(), ALICE);

            ActorDTO recreated = actorService.createActor(createDto("agent-coder", null, null), BOB);

            assertThat(recreated.getId()).isNotNull();
            assertThat(recreated.getOwnerUserId()).isEqualTo(bobId);
        }
    }

    // ── Validation (400) ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("Validation")
    class ValidationTests {

        @Test
        @DisplayName("Blank handle is rejected")
        void shouldRejectBlankHandle() {
            assertThatThrownBy(() -> actorService.createActor(createDto("   ", null, null), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("handle")
                    // WIKI4AI-248, additive: the request key travels with the sentence.
                    .isInstanceOfSatisfying(BadRequestException.class,
                            e -> assertThat(e.getFieldErrors()).containsOnlyKeys("handle"));
        }

        @Test
        @DisplayName("Handle with illegal characters is rejected")
        void shouldRejectIllegalHandle() {
            assertThatThrownBy(() -> actorService.createActor(createDto("agent coder!", null, null), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("letters, digits, dot, dash and underscore")
                    // WIKI4AI-248, additive.
                    .isInstanceOfSatisfying(BadRequestException.class,
                            e -> assertThat(e.getFieldErrors()).containsOnlyKeys("handle"));
        }

        @Test
        @DisplayName("Unknown kind is rejected")
        void shouldRejectUnknownKind() {
            assertThatThrownBy(() -> actorService.createActor(createDto("agent-x", "robot", null), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("Invalid kind")
                    // WIKI4AI-248, additive.
                    .isInstanceOfSatisfying(BadRequestException.class,
                            e -> assertThat(e.getFieldErrors()).containsOnlyKeys("kind"));
        }

        @Test
        @DisplayName("Unknown status is rejected on create and on update")
        void shouldRejectUnknownStatus() {
            assertThatThrownBy(() -> actorService.createActor(createDto("agent-x", null, "sleeping"), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("Invalid status");

            ActorDTO created = actorService.createActor(createDto("agent-x", null, null), ALICE);

            assertThatThrownBy(() -> actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().status("sleeping").build(), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("Invalid status");
        }

        @Test
        @DisplayName("Unknown status filter in the list query is rejected")
        void shouldRejectUnknownStatusFilter() {
            assertThatThrownBy(() -> actorService.listActors("bogus", null, ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("Invalid status");
        }
    }

    // ── Ownership (enforced in the service, not in SecurityConfig) ────────────

    @Nested
    @DisplayName("Ownership rules")
    class OwnershipTests {

        @Test
        @DisplayName("A non-owner cannot update a foreign actor (403)")
        void shouldRejectForeignUpdate() {
            ActorDTO created = actorService.createActor(createDto("alice-agent", null, null), ALICE);

            assertThatThrownBy(() -> actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().status("archived").build(), BOB))
                    .isInstanceOf(AccessDeniedException.class);

            assertThat(actorService.getActor(created.getId(), ALICE).getStatus())
                    .isEqualTo(Actor.STATUS_ACTIVE);
        }

        @Test
        @DisplayName("A non-owner cannot delete a foreign actor (403)")
        void shouldRejectForeignDelete() {
            ActorDTO created = actorService.createActor(createDto("alice-agent", null, null), ALICE);

            assertThatThrownBy(() -> actorService.deleteActor(created.getId(), BOB))
                    .isInstanceOf(AccessDeniedException.class);

            assertThat(actorRepository.findById(created.getId())).isPresent();
        }

        @Test
        @DisplayName("An ADMIN may update and delete anyone's actor")
        void adminMayModifyForeignActor() {
            ActorDTO created = actorService.createActor(createDto("alice-agent", null, null), ALICE);

            ActorDTO updated = actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().status("archived").build(), ADMIN);
            assertThat(updated.getStatus()).isEqualTo(Actor.STATUS_ARCHIVED);

            actorService.deleteActor(created.getId(), ADMIN);
            assertThat(actorRepository.findById(created.getId())).isEmpty();
        }

        @Test
        @DisplayName("An unowned system actor may only be modified by an ADMIN")
        void systemActorIsAdminOnly() {
            ActorDTO created = actorService.createActor(createDto("system-agent", "service", null), ALICE);
            // Simulate a built-in actor that has no owner (seeded outside the API).
            Actor stored = actorRepository.findById(created.getId()).orElseThrow();
            stored.setOwnerUserId(null);
            actorRepository.save(stored);

            assertThatThrownBy(() -> actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().status("paused").build(), BOB))
                    .isInstanceOf(AccessDeniedException.class);

            assertThat(actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().status("paused").build(), ADMIN).getStatus())
                    .isEqualTo(Actor.STATUS_PAUSED);
        }

        @Test
        @DisplayName("An anonymous caller cannot write to the registry")
        void anonymousCallerCannotWrite() {
            assertThatThrownBy(() -> actorService.createActor(createDto("anon-agent", null, null), "anonymous"))
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    // ── Entity defaults ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("Entity defaults")
    class EntityTests {

        @Test
        @DisplayName("Actor normalizes the handle and defaults kind/status on persist")
        void entityDefaults() {
            Actor actor = new Actor();
            actor.setHandle("  Mixed-Case  ");
            actorRepository.saveAndFlush(actor);

            Optional<Actor> stored = actorRepository.findById(actor.getId());
            assertThat(stored).isPresent();
            assertThat(stored.get().getHandle()).isEqualTo("mixed-case");
            assertThat(stored.get().getKind()).isEqualTo(Actor.KIND_AGENT);
            assertThat(stored.get().getStatus()).isEqualTo(Actor.STATUS_ACTIVE);
            assertThat(stored.get().getCreatedAt()).isNotNull();
            assertThat(stored.get().getUpdatedAt()).isNotNull();
            assertThat(stored.get().isSystemActor()).isTrue();
        }
    }

    // ── Presence heartbeat (WIKI4AI-133) ──────────────────────────────────────

    @Nested
    @DisplayName("Presence heartbeat")
    class HeartbeatTests {

        @Test
        @DisplayName("A new actor starts with presence 'idle' and no note")
        void newActorDefaultsToIdlePresence() {
            ActorDTO created = actorService.createActor(createDto("hb-idle", null, null), ALICE);

            assertThat(created.getPresenceStatus()).isEqualTo(Actor.PRESENCE_IDLE);
            assertThat(created.getPresenceNote()).isNull();
            assertThat(created.getLastSeenAt()).isNull();
        }

        @Test
        @DisplayName("Heartbeat sets last_seen_at, presence status and note")
        void heartbeatRecordsPresence() {
            ActorDTO created = actorService.createActor(createDto("hb-basic", null, null), ALICE);

            actorService.heartbeat(created.getId(), ActorHeartbeatDTO.builder()
                    .status("working")
                    .note("implementing WIKI4AI-133")
                    .build(), ALICE);

            Actor stored = actorRepository.findById(created.getId()).orElseThrow();
            assertThat(stored.getLastSeenAt()).isNotNull();
            assertThat(stored.getPresenceStatus()).isEqualTo(Actor.PRESENCE_WORKING);
            assertThat(stored.getPresenceNote()).isEqualTo("implementing WIKI4AI-133");
        }

        @Test
        @DisplayName("A second heartbeat inside the throttle window changes nothing")
        void secondHeartbeatIsThrottled() {
            ActorDTO created = actorService.createActor(createDto("hb-throttle", null, null), ALICE);

            actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("working").note("first").build(), ALICE);
            Actor afterFirst = actorRepository.findById(created.getId()).orElseThrow();
            LocalDateTime firstSeenAt = afterFirst.getLastSeenAt();
            String firstPresence = afterFirst.getPresenceStatus();
            String firstNote = afterFirst.getPresenceNote();

            // Immediately after: inside HEARTBEAT_THROTTLE_SECONDS, with a DIFFERENT
            // status and note. Nothing may be written.
            actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("busy").note("second").build(), ALICE);

            Actor afterSecond = actorRepository.findById(created.getId()).orElseThrow();
            assertThat(afterSecond.getLastSeenAt()).isEqualTo(firstSeenAt);
            assertThat(afterSecond.getPresenceStatus()).isEqualTo(firstPresence);
            assertThat(afterSecond.getPresenceNote()).isEqualTo(firstNote);
        }

        @Test
        @DisplayName("A heartbeat after the throttle window writes again")
        void heartbeatWritesAgainAfterThrottleWindow() {
            ActorDTO created = actorService.createActor(createDto("hb-expired", null, null), ALICE);
            LocalDateTime stale = LocalDateTime.now().minusSeconds(
                    ActorService.HEARTBEAT_THROTTLE_SECONDS + 15);
            actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().lastSeenAt(stale).build(), ALICE);

            actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("busy").note("fresh").build(), ALICE);

            Actor stored = actorRepository.findById(created.getId()).orElseThrow();
            assertThat(stored.getLastSeenAt()).isAfter(stale);
            assertThat(stored.getPresenceStatus()).isEqualTo(Actor.PRESENCE_BUSY);
            assertThat(stored.getPresenceNote()).isEqualTo("fresh");
        }

        @Test
        @DisplayName("A bare heartbeat keeps the last reported presence unchanged")
        void bareHeartbeatKeepsPresence() {
            ActorDTO created = actorService.createActor(createDto("hb-bare", null, null), ALICE);
            actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("busy").note("keep me").build(), ALICE);

            LocalDateTime firstSeenAt = actorRepository.findById(created.getId())
                    .orElseThrow().getLastSeenAt();
            LocalDateTime stale = firstSeenAt.minusSeconds(ActorService.HEARTBEAT_THROTTLE_SECONDS + 5);
            actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().lastSeenAt(stale).build(), ALICE);

            actorService.heartbeat(created.getId(), null, ALICE);

            Actor stored = actorRepository.findById(created.getId()).orElseThrow();
            assertThat(stored.getLastSeenAt()).isAfter(stale);
            assertThat(stored.getPresenceStatus()).isEqualTo(Actor.PRESENCE_BUSY);
            assertThat(stored.getPresenceNote()).isEqualTo("keep me");
        }

        @Test
        @DisplayName("An unknown presence status is rejected")
        void heartbeatRejectsUnknownPresenceStatus() {
            ActorDTO created = actorService.createActor(createDto("hb-badstatus", null, null), ALICE);

            assertThatThrownBy(() -> actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("alien").build(), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("Invalid presence status");

            Actor stored = actorRepository.findById(created.getId()).orElseThrow();
            assertThat(stored.getLastSeenAt()).isNull();
            assertThat(stored.getPresenceStatus()).isEqualTo(Actor.PRESENCE_IDLE);
        }

        @Test
        @DisplayName("A note longer than 256 characters is rejected")
        void heartbeatRejectsOverlongNote() {
            ActorDTO created = actorService.createActor(createDto("hb-longnote", null, null), ALICE);

            assertThatThrownBy(() -> actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().note("x".repeat(257)).build(), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("at most 256 characters");

            assertThat(actorRepository.findById(created.getId()).orElseThrow().getLastSeenAt()).isNull();
        }

        @Test
        @DisplayName("An archived actor cannot send heartbeats")
        void heartbeatRejectsArchivedActor() {
            ActorDTO created = actorService.createActor(createDto("hb-archived", null, null), ALICE);
            actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().status("archived").build(), ALICE);

            assertThatThrownBy(() -> actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("working").build(), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("archived");
        }

        @Test
        @DisplayName("A heartbeat for an unknown actor throws 404")
        void heartbeatUnknownActorIsNotFound() {
            assertThatThrownBy(() -> actorService.heartbeat(999_999L, null, ALICE))
                    .isInstanceOf(EntityNotFoundException.class);
        }

        @Test
        @DisplayName("A heartbeat for a foreign actor is forbidden (403)")
        void heartbeatForeignActorIsForbidden() {
            ActorDTO created = actorService.createActor(createDto("hb-alice", null, null), ALICE);

            assertThatThrownBy(() -> actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("working").build(), BOB))
                    .isInstanceOf(AccessDeniedException.class);

            assertThat(actorRepository.findById(created.getId()).orElseThrow().getLastSeenAt()).isNull();
        }

        @Test
        @DisplayName("An ADMIN may heartbeat anyone's actor")
        void adminMayHeartbeatForeignActor() {
            ActorDTO created = actorService.createActor(createDto("hb-alice-admin", null, null), ALICE);

            actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("busy").build(), ADMIN);

            assertThat(actorRepository.findById(created.getId()).orElseThrow().getLastSeenAt()).isNotNull();
        }

        @Test
        @DisplayName("An anonymous caller cannot send a heartbeat")
        void anonymousCallerCannotHeartbeat() {
            ActorDTO created = actorService.createActor(createDto("hb-anon", null, null), ALICE);

            assertThatThrownBy(() -> actorService.heartbeat(created.getId(), null, "anonymous"))
                    .isInstanceOf(AccessDeniedException.class);
        }

        // ── WIKI4AI-224: the presence word ────────────────────────────────────

        @Test
        @DisplayName("'running' is accepted as an alias and STORED as 'working'")
        void heartbeatStoresRunningAsWorking() {
            ActorDTO created = actorService.createActor(createDto("hb-alias", null, null), ALICE);

            actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("RUNNING").build(), ALICE);

            // Canonical in the column and on the wire: a harness that says 'running'
            // and one that says 'working' store and read back the same word.
            assertThat(actorRepository.findById(created.getId()).orElseThrow()
                    .getPresenceStatus()).isEqualTo(Actor.PRESENCE_WORKING);
            assertThat(actorService.getActor(created.getId(), ALICE).getPresenceStatus())
                    .isEqualTo(Actor.PRESENCE_WORKING);
        }

        @Test
        @DisplayName("'state' carries presence; 'status' wins when both are sent")
        void heartbeatStateCarriesPresenceAndStatusWins() {
            ActorDTO byState = actorService.createActor(createDto("hb-state", null, null), ALICE);
            actorService.heartbeat(byState.getId(),
                    ActorHeartbeatDTO.builder().state("busy").build(), ALICE);
            assertThat(actorRepository.findById(byState.getId()).orElseThrow()
                    .getPresenceStatus()).isEqualTo(Actor.PRESENCE_BUSY);

            ActorDTO both = actorService.createActor(createDto("hb-both", null, null), ALICE);
            actorService.heartbeat(both.getId(), ActorHeartbeatDTO.builder()
                    .status("idle").state("busy").build(), ALICE);
            assertThat(actorRepository.findById(both.getId()).orElseThrow()
                    .getPresenceStatus()).isEqualTo(Actor.PRESENCE_IDLE);
        }

        @Test
        @DisplayName("'error' and 'offline' stay rejected: V17's CHECK does not admit them")
        void heartbeatRejectsWordsTheSchemaCannotStore() {
            ActorDTO created = actorService.createActor(createDto("hb-error", null, null), ALICE);

            assertThatThrownBy(() -> actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("error").build(), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("Invalid presence status");
            assertThatThrownBy(() -> actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().state("offline").build(), ALICE))
                    .isInstanceOf(BadRequestException.class)
                    .hasMessageContaining("Invalid presence status");
        }

        @Test
        @DisplayName("sessionRef and contextUsedPct are accepted; presence still lands")
        void heartbeatAcceptsHarnessFieldsItCannotStore() {
            ActorDTO created = actorService.createActor(createDto("hb-harness", null, null), ALICE);

            actorService.heartbeat(created.getId(), ActorHeartbeatDTO.builder()
                    .state("running").sessionRef("dsh-session-42").contextUsedPct(37).build(), ALICE);

            Actor stored = actorRepository.findById(created.getId()).orElseThrow();
            assertThat(stored.getLastSeenAt()).isNotNull();
            assertThat(stored.getPresenceStatus()).isEqualTo(Actor.PRESENCE_WORKING);
        }
    }

    // ── Presence staleness (WIKI4AI-224) ──────────────────────────────────────

    @Nested
    @DisplayName("Presence derived from the age of last_seen_at")
    class PresenceStalenessTests {

        @Test
        @DisplayName("A fresh heartbeat reads back as the reported presence")
        void freshHeartbeatReadsAsReported() {
            ActorDTO created = actorService.createActor(createDto("st-fresh", null, null), ALICE);
            actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("working").build(), ALICE);

            ActorDTO read = actorService.getActor(created.getId(), ALICE);

            assertThat(read.getPresenceStatus()).isEqualTo("working");
            assertThat(read.getPresenceEffective()).isEqualTo("working");
            assertThat(read.getPresenceStaleMinutes())
                    .isEqualTo(ActorService.DEFAULT_PRESENCE_STALE_MINUTES);
            assertThat(read.getLastHeartbeatAt()).isEqualTo(read.getLastSeenAt());
        }

        @Test
        @DisplayName("An old heartbeat reads as offline and the report is left alone")
        void staleHeartbeatReadsAsOffline() {
            ActorDTO created = actorService.createActor(createDto("st-stale", null, null), ALICE);
            actorService.heartbeat(created.getId(),
                    ActorHeartbeatDTO.builder().status("working").build(), ALICE);
            LocalDateTime old = LocalDateTime.now()
                    .minusMinutes(ActorService.DEFAULT_PRESENCE_STALE_MINUTES + 5L);
            actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().lastSeenAt(old).build(), ALICE);

            ActorDTO read = actorService.getActor(created.getId(), ALICE);

            assertThat(read.getPresenceEffective()).isEqualTo(Actor.PRESENCE_OFFLINE);
            // The raw report survives the derivation — that is the whole point of
            // deriving instead of writing.
            assertThat(read.getPresenceStatus()).isEqualTo("working");
            // And nothing was written back to the column.
            assertThat(actorRepository.findById(created.getId()).orElseThrow()
                    .getPresenceStatus()).isEqualTo(Actor.PRESENCE_WORKING);
        }

        @Test
        @DisplayName("An actor that never heartbeated is offline, not idle")
        void neverSeenActorIsOffline() {
            ActorDTO created = actorService.createActor(createDto("st-never", null, null), ALICE);

            ActorDTO read = actorService.getActor(created.getId(), ALICE);

            assertThat(read.getPresenceStatus()).isEqualTo(Actor.PRESENCE_IDLE);
            assertThat(read.getPresenceEffective()).isEqualTo(Actor.PRESENCE_OFFLINE);
            assertThat(read.getLastHeartbeatAt()).isNull();
        }

        @Test
        @DisplayName("The list derives presence for every row it returns")
        void listDerivesPresencePerRow() {
            ActorDTO fresh = actorService.createActor(createDto("st-list-fresh", null, null), ALICE);
            ActorDTO old = actorService.createActor(createDto("st-list-old", null, null), ALICE);
            actorService.heartbeat(fresh.getId(),
                    ActorHeartbeatDTO.builder().status("busy").build(), ALICE);
            actorService.heartbeat(old.getId(),
                    ActorHeartbeatDTO.builder().status("busy").build(), ALICE);
            actorService.updateActor(old.getId(), ActorUpdateDTO.builder()
                    .lastSeenAt(LocalDateTime.now()
                            .minusMinutes(ActorService.DEFAULT_PRESENCE_STALE_MINUTES + 1L))
                    .build(), ALICE);

            List<ActorDTO> listed = actorService.listActors(null, null, ALICE);

            assertThat(listed).filteredOn(a -> a.getHandle().startsWith("st-list"))
                    .extracting(ActorDTO::getPresenceEffective)
                    // ordered by handle: st-list-fresh, st-list-old
                    .containsExactly("busy", "offline");
        }
    }

    // ── projectId filter of GET /api/v1/actors (WIKI4AI-224) ──────────────────

    @Nested
    @DisplayName("projectId filter of the actor list")
    class ProjectFilterTests {

        private final List<Project> createdProjects = new ArrayList<>();

        @AfterEach
        void removeCreatedProjects() {
            // Targeted cleanup: the shared H2 outlives this class, and a blanket
            // projectRepository.deleteAll() here would try to delete projects whose
            // project_permissions rows another class left behind.
            for (Project project : createdProjects) {
                projectActorRepository.findByProjectId(project.getId())
                        .forEach(projectActorRepository::delete);
                projectRepository.deleteById(project.getId());
            }
            createdProjects.clear();
        }

        private User user(String username) {
            return userRepository.findByUsername(username).orElseThrow();
        }

        private Project project(String visibility, User owner) {
            Project project = new Project();
            project.setName("A224 " + System.nanoTime());
            project.setVisibility(visibility);
            project.setOwner(owner);
            createdProjects.add(project);
            return projectRepository.save(project);
        }

        private void assign(Long projectId, Long actorId) {
            projectActorRepository.save(ProjectActor.builder()
                    .projectId(projectId)
                    .actorId(actorId)
                    .role(ProjectActor.ROLE_WORKER)
                    .build());
        }

        @Test
        @DisplayName("Only actors assigned to the project are listed")
        void listsOnlyProjectMembers() {
            Project project = project(Project.VISIBILITY_PUBLIC, user(ALICE));
            ActorDTO member = actorService.createActor(createDto("pf-member", null, null), ALICE);
            actorService.createActor(createDto("pf-outsider", null, null), ALICE);
            assign(project.getId(), member.getId());

            assertThat(actorService.listActors(null, project.getId(), BOB))
                    .extracting(ActorDTO::getHandle).containsExactly("pf-member");
        }

        @Test
        @DisplayName("Composes with the status filter, ordering by handle kept")
        void composesWithStatusFilter() {
            Project project = project(Project.VISIBILITY_PUBLIC, user(ALICE));
            ActorDTO active = actorService.createActor(createDto("pf-b-active", null, "active"), ALICE);
            ActorDTO paused = actorService.createActor(createDto("pf-a-paused", null, "paused"), ALICE);
            assign(project.getId(), active.getId());
            assign(project.getId(), paused.getId());

            assertThat(actorService.listActors("paused", project.getId(), ALICE))
                    .extracting(ActorDTO::getHandle).containsExactly("pf-a-paused");
        }

        @Test
        @DisplayName("An unknown project is 404, not a silently empty list")
        void unknownProjectIsNotFound() {
            assertThatThrownBy(() -> actorService.listActors(null, 999_999L, ALICE))
                    .isInstanceOf(EntityNotFoundException.class);
        }

        @Test
        @DisplayName("Someone else's private project is 404 — its roster is not leaked")
        void privateProjectOfSomeoneElseIsNotFound() {
            Project secret = project(Project.VISIBILITY_PRIVATE, user(ALICE));
            ActorDTO member = actorService.createActor(createDto("pf-secret", null, null), ALICE);
            assign(secret.getId(), member.getId());

            assertThatThrownBy(() -> actorService.listActors(null, secret.getId(), BOB))
                    .isInstanceOf(EntityNotFoundException.class);
            // Its owner sees it, with the same membership answer.
            assertThat(actorService.listActors(null, secret.getId(), ALICE))
                    .extracting(ActorDTO::getHandle).containsExactly("pf-secret");
        }
    }

    // ── Runtime profile (WIKI4AI-224) ─────────────────────────────────────────

    @Nested
    @DisplayName("Runtime profile")
    class RuntimeProfileTests {

        @Test
        @DisplayName("create returns the profile it was given, and stores it")
        void createReturnsTheProfile() {
            ActorDTO created = actorService.createActor(ActorCreateDTO.builder()
                    .handle("profile-agent").kind(Actor.KIND_AGENT)
                    .harnessType("some-harness").endpoint("https://agent.internal/run/1")
                    .model("a-model-id").contextWindow(200_000).capacity(3).sessionRef("session-42")
                    .build(), ALICE);

            assertThat(created.getHarnessType()).isEqualTo("some-harness");
            assertThat(created.getEndpoint()).isEqualTo("https://agent.internal/run/1");
            assertThat(created.getModel()).isEqualTo("a-model-id");
            assertThat(created.getContextWindow()).isEqualTo(200_000);
            assertThat(created.getCapacity()).isEqualTo(3);
            assertThat(created.getSessionRef()).isEqualTo("session-42");
            assertThat(actorRepository.findByHandle("profile-agent").orElseThrow().getCapacity())
                    .as("stored, not only echoed back").isEqualTo(3);
        }

        @Test
        @DisplayName("PUT changes the profile field by field, like every other field of the DTO")
        void putUpdatesTheProfilePartially() {
            ActorDTO created = actorService.createActor(ActorCreateDTO.builder()
                    .handle("profile-put").capacity(2).sessionRef("session-1").build(), ALICE);

            ActorDTO updated = actorService.updateActor(created.getId(),
                    ActorUpdateDTO.builder().sessionRef("session-2").build(), ALICE);

            assertThat(updated.getSessionRef()).isEqualTo("session-2");
            assertThat(updated.getCapacity())
                    .as("a field the PUT does not name keeps its value").isEqualTo(2);
            assertThat(updated.getHarnessType()).isNull();
        }

        @Test
        @DisplayName("an actor that never states a capacity means 1 — the V39 column default")
        void actorWithoutProfileDefaultsToCapacityOne() {
            ActorDTO created = actorService.createActor(createDto("no-profile", null, null), ALICE);

            assertThat(created.getCapacity()).isEqualTo(1);
            assertThat(created.getHarnessType()).isNull();
            assertThat(created.getContextWindow()).isNull();
        }

        @Test
        @DisplayName("capacity < 1 odmietne schéma — zrkadlo CHECK z V39 na entite skutočne je")
        void capacityBelowOneIsRejectedByTheSchema() {
            assertThatThrownBy(() -> actorRepository.saveAndFlush(Actor.builder()
                    .handle("zero-capacity").kind(Actor.KIND_AGENT)
                    .status(Actor.STATUS_ACTIVE).capacity(0).build()))
                    .as("V39 declares chk_actors_capacity and Actor mirrors it as @Check; "
                            + "without that mirror the H2 schema has no invariant to test")
                    .isInstanceOf(DataIntegrityViolationException.class);
        }

        @Test
        @DisplayName("old caller, old body: every field it read before is still there, plus the new ones")
        void responseShapeIsAdditive() throws Exception {
            ActorDTO created = actorService.createActor(createDto("shape-agent", null, null), ALICE);

            List<String> fields = new ArrayList<>();
            objectMapper.readTree(objectMapper.writeValueAsString(created)).fieldNames()
                    .forEachRemaining(fields::add);

            // D-85/3: a field that disappears breaks an agent wired to this API today.
            assertThat(fields)
                    .contains("id", "handle", "displayName", "kind", "ownerUserId", "systemLabel",
                            "capabilities", "webhookUrl", "lastSeenAt", "status", "presenceStatus",
                            "presenceNote", "createdAt", "updatedAt",
                            "lastSeenAtUtc", "createdAtUtc", "updatedAtUtc")
                    .contains("harnessType", "endpoint", "model", "contextWindow", "capacity",
                            "sessionRef");
        }
    }
}
