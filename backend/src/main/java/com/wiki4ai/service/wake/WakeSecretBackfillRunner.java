package com.wiki4ai.service.wake;

import com.wiki4ai.service.WakeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * WI 104: one backfill pass at startup, moving legacy plaintext wake secrets into
 * the encrypted column.
 *
 * <p>At startup rather than in the migration: Flyway cannot call the app's key, and
 * a key embedded in a migration would be the same leak the card exists to close.
 * The pass is idempotent (see {@link WakeService#encryptLegacySecrets()}), so
 * restarting an already-migrated instance costs one indexed read and writes
 * nothing. With no key configured it is a no-op — the same decision the write
 * path makes, stated once in the service and inherited here.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WakeSecretBackfillRunner implements ApplicationRunner {

    private final WakeService wakeService;

    @Override
    public void run(ApplicationArguments args) {
        try {
            wakeService.encryptLegacySecrets();
        } catch (RuntimeException e) {
            // A failed backfill must not take the application down: the secrets it
            // did not move are still usable as plaintext, and the next start tries
            // again. Losing the app to finish a security card is the wrong trade.
            log.error("wake secret backfill did not complete: {}", e.getMessage(), e);
        }
    }
}
