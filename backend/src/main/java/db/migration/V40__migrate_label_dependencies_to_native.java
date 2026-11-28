package db.migration;

import com.wiki4ai.migration.LabelDependencyMigration;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Flyway V40 — WIKI4AI-236: the label convention of WIKI4AI-244 translated into
 * the native dependencies and campaigns of WIKI4AI-236.
 *
 * <p>The card's deployment sentence — „pri nasadení sa existujúce štítky
 * automaticky prevedú na natívne údaje … Je to idempotentný skript s dry-run
 * výpisom. Štítky po migrácii ostanú len pre spätnú kompatibilitu.“ — is
 * implemented by {@link LabelDependencyMigration}; this class is only the
 * Flyway entry point and the dry-run listing: the report's plan lines are
 * logged at INFO, so the migration log states every edge it created and every
 * edge it refused (cycle, unresolved ref, self-dependency). The version number
 * V40 is reserved on wiki4ai work item 6, decision comment 1073 (D-104); the
 * ladder guard {@code ProjectRoleAliasMigrationTest$Version} carries the owner.
 *
 * <p>Why a Java-based migration and not SQL: see the class javadoc of
 * {@link LabelDependencyMigration} — cycle-safe label translation cannot be
 * expressed portably (V34 itself refused recursive closures), and D-106 runs
 * migrations on real Postgres while tests build the schema from entities on H2.
 * The JDBC statements here are the portable subset both speak.
 */
public class V40__migrate_label_dependencies_to_native extends BaseJavaMigration {

    private static final Logger log =
            LoggerFactory.getLogger(V40__migrate_label_dependencies_to_native.class);

    @Override
    public void migrate(Context context) throws Exception {
        LabelDependencyMigration.Report report =
                new LabelDependencyMigration(context.getConnection(), false).run();
        report.plan().forEach(line -> log.info("[V40 label→native] {}", line));
        log.info("[V40 label→native] done: {} item edges, {} memberships, {} campaign"
                        + " dependencies, {} campaigns created; skipped existing={},"
                        + " cycle={}, unresolved={}, self={}, no-membership={}; bare"
                        + " 'bug' labels reported={}",
                report.itemEdgesCreated(), report.membershipsCreated(),
                report.campaignEdgesCreated(), report.campaignsCreated(),
                report.skippedExisting(), report.skippedCycle(), report.skippedUnresolved(),
                report.skippedSelf(), report.skippedNoMembership(), report.bareBugLabelsSeen());
    }
}
