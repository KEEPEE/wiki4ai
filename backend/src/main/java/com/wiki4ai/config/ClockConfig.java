package com.wiki4ai.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * The one {@link Clock} the application reads the time from.
 *
 * <p>It exists so that "what time is it" has exactly one answer in one place. A service
 * that calls {@code Instant.now()} directly is not wrong until the day its test asserts
 * something about a window — then the assertion depends on the hour the suite happened to
 * run at, which is the defect WIKI4AI-251 hit: a fixture that opened a window "for the
 * rest of today" and closed it an hour later went red when the runner started at 23:01,
 * and green again on the next commit. The fix was not a better fixture; it was that the
 * code under test takes its now from somewhere it can be told.
 *
 * <h2>Production behaviour is unchanged</h2>
 * {@code Clock.systemDefaultZone()} is what {@code Instant.now()} and
 * {@code ZonedDateTime.now(zone)} already used: the same instant, and the zone a caller
 * passes still wins over the clock's zone ({@code ZonedDateTime.ofInstant(instant, zone)}
 * reads the instant, not the clock's zone). Injecting this bean therefore moves a
 * dependency, it does not move a value.
 *
 * <h2>Why a bean and not a default parameter</h2>
 * A default would leave two ways to get a clock — the injected one and the implicit one —
 * and the second is the one a test forgets to change. One bean means a test that wants a
 * different now replaces one thing ({@code @MockBean Clock}) and every service that reads
 * the time follows it.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemDefaultZone();
    }
}
