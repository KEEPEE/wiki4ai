package com.wiki4ai.service;

import com.wiki4ai.dto.ActorCreateDTO;
import com.wiki4ai.dto.ActorDTO;
import com.wiki4ai.dto.ActorEventDTO;
import com.wiki4ai.dto.ActorEventRequestDTO;
import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.model.ActorEvent;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorEventRepository;
import com.wiki4ai.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WIKI4AI-232: what the platform stores when a harness reports the health of its own
 * session. The acceptance of the card is that the watchdog no longer reads harness
 * logs — which is only true if a report survives the call and is readable back out of
 * the table, so these tests assert the row, not only the HTTP status. The rules that
 * turn reports into alerts are tested with the rules themselves.
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("POST /api/v1/actors/{id}/events (WIKI4AI-232)")
class ActorHealthEventsIntegrationTest {

    @Autowired private ActorHealthService healthService;
    @Autowired private ActorService actorService;
    @Autowired private UserRepository userRepository;
    @Autowired private ActorEventRepository eventRepository;

    private User user(String prefix, Role role) {
        String username = prefix + "_" + System.nanoTime();
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(role);
        return userRepository.save(user);
    }

    private ActorDTO actor(String prefix, String ownerUsername) {
        return actorService.createActor(ActorCreateDTO.builder()
                .handle(prefix + "-" + System.nanoTime()).build(), ownerUsername);
    }

    @Test
    @DisplayName("hlásenie sa uloží a vráti aj s id; poradie číta od najnovšieho")
    void eventIsPersistedAndReadBackNewestFirst() {
        User owner = user("h232a", Role.USER);
        ActorDTO created = actor("h232a", owner.getUsername());

        ActorEventDTO first = healthService.recordEvent(created.getId(),
                ActorEventRequestDTO.builder().eventType(ActorEvent.TYPE_COMPACTION_FAILED)
                        .detail("compact 1/3 failed").sessionRef("sess-1").build(),
                owner.getUsername());
        healthService.recordEvent(created.getId(),
                ActorEventRequestDTO.builder().eventType(ActorEvent.TYPE_CONTEXT_USAGE)
                        .pct(91).build(),
                owner.getUsername());

        assertThat(first.getId()).as("the caller gets the row it wrote").isNotNull();
        assertThat(first.getActorId()).isEqualTo(created.getId());
        assertThat(first.getCreatedAt()).as("stamped by the server, not the caller").isNotNull();
        assertThat(first.getCreatedAtUtc()).endsWith("Z");

        // The rows are really in the table, newest first — not only in the response.
        // Ordering is by id, so two reports in one millisecond still have a first.
        List<ActorEvent> rows = eventRepository.findByActorIdOrderByIdDesc(
                created.getId(), PageRequest.of(0, 10)).getContent();
        assertThat(rows).extracting(ActorEvent::getEventType)
                .containsExactly(ActorEvent.TYPE_CONTEXT_USAGE, ActorEvent.TYPE_COMPACTION_FAILED);
        assertThat(rows.get(1).getSessionRef()).isEqualTo("sess-1");
        assertThat(rows.get(0).getContextPct()).isEqualTo(91);
    }

    @Test
    @DisplayName("context_usage bez pct je 400 — typ je číslo, alebo nič")
    void contextUsageRequiresPct() {
        User owner = user("h232b", Role.USER);
        ActorDTO created = actor("h232b", owner.getUsername());

        assertThatThrownBy(() -> healthService.recordEvent(created.getId(),
                ActorEventRequestDTO.builder().eventType(ActorEvent.TYPE_CONTEXT_USAGE).build(),
                owner.getUsername()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("pct");
    }

    @Test
    @DisplayName("neznámy event_type je 400, ktoré vymenuje prípustné hodnoty")
    void unknownTypeIsRejectedLoudly() {
        User owner = user("h232c", Role.USER);
        ActorDTO created = actor("h232c", owner.getUsername());

        // The loudness is the point: the caller is a harness adapter written by
        // somebody who is not reading this code, and a silent drop is the failure
        // this card retires.
        assertThatThrownBy(() -> healthService.recordEvent(created.getId(),
                ActorEventRequestDTO.builder().eventType("context_overflow").build(),
                owner.getUsername()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("context_overflow")
                .hasMessageContaining("compaction_failed")
                .hasMessageContaining("subagent_failed");

        assertThatThrownBy(() -> healthService.recordEvent(created.getId(),
                ActorEventRequestDTO.builder().build(), owner.getUsername()))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("event_type is required");
    }

    @Test
    @DisplayName("cudzí actor hlásiť nemôže (403), ADMIN áno — rovnaké pravidlo ako heartbeat")
    void writeIsOwnerOrAdminOnly() {
        User owner = user("h232d", Role.USER);
        User stranger = user("h232d-s", Role.USER);
        User admin = user("h232d-a", Role.ADMIN);
        ActorDTO created = actor("h232d", owner.getUsername());
        ActorEventRequestDTO body = ActorEventRequestDTO.builder()
                .eventType(ActorEvent.TYPE_STUCK).build();

        assertThatThrownBy(() -> healthService.recordEvent(created.getId(), body,
                stranger.getUsername())).isInstanceOf(AccessDeniedException.class);

        healthService.recordEvent(created.getId(), body, admin.getUsername());
        healthService.recordEvent(created.getId(), body, owner.getUsername());
        assertThat(eventRepository.findByActorIdOrderByIdDesc(
                created.getId(), PageRequest.of(0, 10))).hasSize(2);
    }

    @Test
    @DisplayName("neznámy actor je 404; hlásenie nepatrí nikomu inému")
    void unknownActorIs404() {
        User reader = user("h232e-r", Role.USER);
        assertThatThrownBy(() -> healthService.recordEvent(999_999_999L,
                ActorEventRequestDTO.builder().eventType(ActorEvent.TYPE_STUCK).build(),
                reader.getUsername()))
                .isInstanceOf(EntityNotFoundException.class);
    }
}
