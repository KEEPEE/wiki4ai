package com.wiki4ai.service;

import com.wiki4ai.dto.ActorAlertDTO;
import com.wiki4ai.dto.ActorCreateDTO;
import com.wiki4ai.dto.ActorDTO;
import com.wiki4ai.dto.ActorEventRequestDTO;
import com.wiki4ai.model.ActorEvent;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorAlertRepository;
import com.wiki4ai.repository.UserRepository;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WIKI4AI-232: the rules that turn health reports into alerts. The acceptance is "a
 * failed compaction raises an alert <em>before</em> the crash", so the tests assert the
 * alert record — its rule, its sentence — and not only that a row appeared.
 *
 * <p>Thresholds are the defaults of {@code application.yml} (85 %, 2 failures in 60
 * min), the same numbers the card names.
 */
@SpringBootTest
@ActiveProfiles("test")
@DisplayName("Pravidlá upozornení z hlásení zdravia (WIKI4AI-232)")
class ActorHealthAlertsIntegrationTest {

    @Autowired private ActorHealthService healthService;
    @Autowired private ActorService actorService;
    @Autowired private UserRepository userRepository;
    @Autowired private ActorAlertRepository alertRepository;

    /** An actor and the username that owns it — the handle is not the username. */
    private record Fixture(ActorDTO actor, String owner) {
    }

    private Fixture fixture(String prefix) {
        String username = prefix + "_" + System.nanoTime();
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(Role.USER);
        userRepository.save(user);
        return new Fixture(actorService.createActor(ActorCreateDTO.builder()
                .handle(prefix + "-" + System.nanoTime()).build(), username), username);
    }

    private void report(Fixture fixture, String type, Integer pct) {
        healthService.recordEvent(fixture.actor().getId(), ActorEventRequestDTO.builder()
                .eventType(type).pct(pct).build(), fixture.owner());
    }

    private List<ActorAlertDTO> alerts(Fixture fixture) {
        return healthService.listAlerts(fixture.actor().getId(), 0, 50);
    }

    @Test
    @DisplayName("kontext nad prahom dvihne context_high s odporúčaním v detaili")
    void contextAboveThresholdRaisesAlert() {
        Fixture fixture = fixture("h232r1");

        report(fixture, ActorEvent.TYPE_CONTEXT_USAGE, 91);

        List<ActorAlertDTO> raised = alerts(fixture);
        assertThat(raised).hasSize(1);
        assertThat(raised.get(0).getRuleKey()).isEqualTo("context_high");
        assertThat(raised.get(0).getDetail())
                .contains("91")
                .contains("checkpoint")
                .contains("novú reláciu");
        assertThat(raised.get(0).isResolved()).isFalse();
        assertThat(raised.get(0).getCreatedAtUtc()).endsWith("Z");
    }

    @Test
    @DisplayName("práve prah (85) nie je presiahnutý — žiadne upozornenie")
    void thresholdItselfDoesNotRaise() {
        Fixture fixture = fixture("h232r2");
        report(fixture, ActorEvent.TYPE_CONTEXT_USAGE, 85);
        assertThat(alerts(fixture)).isEmpty();
    }

    @Test
    @DisplayName("druhá zlyhaná kompakcia v okne dvihne compaction_repeated; tretia ho nezdvojnásobí")
    void secondCompactionFailureRaisesOnce() {
        Fixture fixture = fixture("h232r3");

        report(fixture, ActorEvent.TYPE_COMPACTION_FAILED, null);
        // One failure is normal — a harness retries. Only the second is the shape of
        // a session that will not survive its next turn.
        assertThat(alerts(fixture)).isEmpty();

        report(fixture, ActorEvent.TYPE_COMPACTION_FAILED, null);
        List<ActorAlertDTO> raised = alerts(fixture);
        assertThat(raised).hasSize(1);
        assertThat(raised.get(0).getRuleKey()).isEqualTo("compaction_repeated");
        assertThat(raised.get(0).getDetail())
                .contains("2×")
                .contains("checkpoint")
                .contains("novú reláciu");

        // The rule re-fires on every further report; the reader must still get ONE
        // alert per problem, not one per report.
        report(fixture, ActorEvent.TYPE_COMPACTION_FAILED, null);
        assertThat(alerts(fixture)).hasSize(1);
    }

    @Test
    @DisplayName("log hlásení aj upozornenia číta aj necudzí user; neznámy actor je 404")
    void readsAreOpenAndUnknownActorIs404() {
        Fixture fixture = fixture("h232r4");
        report(fixture, ActorEvent.TYPE_CONTEXT_USAGE, 95);

        // The watchdog is not the actor's owner — reading has to be open to it.
        assertThat(healthService.listEvents(fixture.actor().getId(), 0, 50)).hasSize(1);
        assertThat(alerts(fixture)).hasSize(1);

        assertThatThrownBy(() -> healthService.listAlerts(999_999_999L, 0, 50))
                .isInstanceOf(EntityNotFoundException.class);
        assertThatThrownBy(() -> healthService.listEvents(999_999_999L, 0, 50))
                .isInstanceOf(EntityNotFoundException.class);
    }
}
