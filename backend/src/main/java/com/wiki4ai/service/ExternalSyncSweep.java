package com.wiki4ai.service;

import com.wiki4ai.service.ExternalSyncService.ExternalSyncOutcome;
import com.wiki4ai.service.ExternalSyncService.Outcome;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * WIKI4AI-231 MR3: the scheduled trigger of the external sync loop, the same
 * two-layer shape as {@link WorkItemLeaseReaper} — the operation lives in
 * {@link ExternalSyncService} (tests call it directly and know exactly what
 * ran), this class is a timer that calls it and nothing else. The test profile
 * removes {@code @EnableScheduling} (see {@link com.wiki4ai.config.SchedulingConfig}),
 * so no background thread can write to a tracker between two assertions.
 *
 * <h2>Why the loop, not an inline write on review→done</h2>
 * A tracker write inside the API transaction would either roll back a valid
 * {@code done} because a tracker is down, or leave the tracker holding a
 * comment for a transition the database then refused. The loop keeps the two
 * systems apart and still satisfies the acceptance — "done vo wiki4ai prepne
 * Jira úlohu na Hotovo s komentárom" — one sweep interval later, and the
 * drift surface keeps showing any gap until it closes.
 *
 * <h2>Failures stay visible</h2>
 * One sweep exception must not take the scheduler down, so it is logged —
 * but every per-item failure is logged too, naming the item, the ref and the
 * outcome. Nothing about a failed sync is silent.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExternalSyncSweep {

    private final ExternalSyncService externalSyncService;

    /**
     * The scheduled trigger. Default period 60 s, configurable with
     * {@code wiki4ai.external.sync-millis}.
     */
    @Scheduled(fixedDelayString = "${wiki4ai.external.sync-millis:60000}")
    public void sweepDoneItems() {
        try {
            for (ExternalSyncOutcome outcome : externalSyncService.syncDoneItems()) {
                if (outcome.outcome() != Outcome.SYNCED && outcome.outcome() != Outcome.IN_SYNC) {
                    log.warn("external sync of work item {} ({}): {} — {}",
                            outcome.workItemId(), outcome.externalRef(),
                            outcome.outcome(), outcome.detail());
                }
            }
        } catch (RuntimeException e) {
            log.warn("the external sync sweep failed: {}", e.getMessage());
        }
    }
}
