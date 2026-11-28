package com.wiki4ai.service;

import com.wiki4ai.dto.ActorCreateDTO;
import com.wiki4ai.dto.ActorDTO;
import com.wiki4ai.dto.ActorHeartbeatDTO;
import com.wiki4ai.dto.ActorUpdateDTO;
import com.wiki4ai.model.Actor;
import com.wiki4ai.model.Role;
import com.wiki4ai.model.User;
import com.wiki4ai.repository.ActorRepository;
import com.wiki4ai.repository.UserRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-224: the staleness threshold is a property, not a constant.
 * <p>
 * A separate class because the whole point is a different value of
 * {@code wiki4ai.presence.stale-minutes}: with the default of 10 minutes a heartbeat
 * three minutes old is fresh, so the assertion below can only pass if the property
 * was actually read. The test profile overrides properties exactly the way the
 * reaper switches in {@code application-test.properties} do — the value under test
 * belongs to the context, not to the code.
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "wiki4ai.presence.stale-minutes=2")
@DisplayName("wiki4ai.presence.stale-minutes (WIKI4AI-224)")
class ActorPresenceStaleMinutesTest {

    @Autowired
    private ActorService actorService;

    @Autowired
    private ActorRepository actorRepository;

    @Autowired
    private UserRepository userRepository;

    @Test
    @DisplayName("Prah z konfigurácie rozhoduje a DTO ho vráti")
    void propertyDrivesTheThresholdAndTheDtoReportsIt() {
        String username = "p224_" + System.nanoTime();
        User user = new User();
        user.setUsername(username);
        user.setEmail(username + "@test.local");
        user.setPassword("not-a-real-hash");
        user.setRole(Role.USER);
        userRepository.save(user);

        ActorDTO created = actorService.createActor(
                ActorCreateDTO.builder().handle("p224-" + System.nanoTime()).build(), username);
        actorService.heartbeat(created.getId(),
                ActorHeartbeatDTO.builder().status("working").build(), username);
        actorService.updateActor(created.getId(), ActorUpdateDTO.builder()
                .lastSeenAt(LocalDateTime.now().minusMinutes(3L)).build(), username);

        ActorDTO read = actorService.getActor(created.getId(), username);

        // 3 minutes old against a threshold of 2: offline. Against the default of 10
        // it would be 'working', which is what makes this a test of the property.
        assertThat(read.getPresenceStaleMinutes()).isEqualTo(2);
        assertThat(read.getPresenceEffective()).isEqualTo(Actor.PRESENCE_OFFLINE);
        assertThat(read.getPresenceStatus()).isEqualTo(Actor.PRESENCE_WORKING);
        assertThat(actorRepository.findById(created.getId()).orElseThrow()
                .getPresenceStatus()).isEqualTo(Actor.PRESENCE_WORKING);
    }
}
