package com.wiki4ai.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The scheduled trigger of the WIKI4AI-239 watch, shaped exactly like
 * {@link WorkItemLeaseReaper}: {@link AgentWatchService#scanAll()} is the operation
 * a test calls and knows the row effects of; this class is a trigger that calls it
 * and nothing else. The test profile removes {@code @EnableScheduling} through
 * {@code wiki4ai.work-items.scheduling-enabled=false} (see
 * {@link com.wiki4ai.config.SchedulingConfig}), so no background sweep can move a
 * row between another test's assertions.
 * <p>
 * {@code wiki4ai.watch.enabled=false} switches the watch off on one instance without
 * touching the lease reaper's scheduler — an operator who finds the notifications
 * noisy has one property to set, and the two periodic jobs stay independently
 * switchable.
 * <p>
 * A failed tick is one missed tick: the exception is logged and swallowed, the next
 * tick retries, and the dedup of {@code AgentWatchService} makes a retry over a
 * half-written state impossible to double-notify.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "wiki4ai.watch.enabled", havingValue = "true", matchIfMissing = true)
public class AgentWatchSweep {

    private final AgentWatchService agentWatchService;

    /**
     * The scheduled trigger. Default period 60 s, configurable with
     * {@code wiki4ai.watch.sweep-millis}. The thresholds themselves are minutes —
     * sweeping faster than a minute costs nothing and makes a stall visible within a
     * minute of crossing the threshold, which is what the director's script wanted.
     */
    @Scheduled(fixedDelayString = "${wiki4ai.watch.sweep-millis:60000}")
    public void sweep() {
        try {
            int notified = agentWatchService.scanAll();
            if (notified > 0) {
                log.info("agent-watch sweep wrote {} notification(s)", notified);
            }
        } catch (RuntimeException e) {
            log.error("agent-watch sweep failed; it will run again on the next tick: {}",
                    e.getMessage(), e);
        }
    }
}
