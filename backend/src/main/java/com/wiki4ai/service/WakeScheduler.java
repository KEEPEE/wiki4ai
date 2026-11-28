package com.wiki4ai.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * The heartbeat of WIKI4AI-218: one thread, one pass every {@value #TICK_SECONDS}
 * seconds, over every enabled wake configuration.
 *
 * <h2>Why a single thread</h2>
 * The card's constraint is that local models run as <b>one instance</b> and parallel
 * requests overload it. A pool of wake workers would multiply exactly that load at the
 * worst moment — several agents idle at once. One thread also makes the coalescing
 * window trivially correct: two ticks can never race for the same actor.
 *
 * <h2>Why 30 seconds and not an event hook</h2>
 * The card's acceptance is "a comment for an idle agent → a prompt within a minute".
 * A 30-second tick satisfies that with a margin and keeps the wake a reader of the
 * inbox projection instead of a second writer of its relevance rules. The trade is
 * latency: a wake is never faster than the next tick. That is the right trade for a
 * system whose agents take minutes per turn anyway.
 *
 * <h2>Off in tests</h2>
 * {@code wiki4ai.wake.scheduler-enabled=false} in the test profile. A background tick
 * during an integration test would write delivery rows the test is trying to count.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "wiki4ai.wake.scheduler-enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class WakeScheduler {

    public static final int TICK_SECONDS = 30;

    private final WakeService wakeService;

    private ScheduledExecutorService executor;
    private ScheduledFuture<?> future;

    @PostConstruct
    void start() {
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "wiki4ai-wake");
            thread.setDaemon(true);
            return thread;
        });
        future = executor.scheduleWithFixedDelay(
                this::pass, TICK_SECONDS, TICK_SECONDS, TimeUnit.SECONDS);
        log.info("wake scheduler started, one pass every {}s", TICK_SECONDS);
    }

    private void pass() {
        try {
            int sent = wakeService.tick();
            if (sent > 0) {
                log.info("wake pass delivered {} wake(s)", sent);
            }
        } catch (RuntimeException e) {
            // The scheduler must outlive a bad configuration. scheduleWithFixedDelay
            // would silently stop repeating after an uncaught exception, which is how
            // a wake system dies without anyone noticing for days.
            log.error("wake pass threw, scheduler continues: {}", e.toString(), e);
        }
    }

    @PreDestroy
    void stop() {
        if (future != null) {
            future.cancel(false);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }
}
