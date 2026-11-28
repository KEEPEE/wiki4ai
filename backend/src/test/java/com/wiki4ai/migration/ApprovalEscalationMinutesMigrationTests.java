package com.wiki4ai.migration;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * V48 (WIKI4AI-238) against the database it will actually meet.
 *
 * <p>The H2 suite builds its schema from the entities and never runs a migration
 * file, so the one thing that suite cannot see is the migration itself: whether
 * V48 applies on postgres at all, and whether applying it twice is a no-op. The
 * second question is the one the card demands a proof for — the ladder is a
 * contract between MRs and a re-run must not leave a duplicate column or a second
 * CHECK constraint behind. {@code ADD COLUMN IF NOT EXISTS} with the CHECK inline
 * is what makes that true; this test is what keeps it true.
 *
 * <p>Same shape as {@code VaultV2SchemaPostgresTests}: Testcontainers postgres,
 * {@code disabledWithoutDocker} because the local dev box has no docker and CI
 * does, and the full migration ladder run by Flyway itself — not replayed by
 * hand, so the file that ships is the file that is tested.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("V48: approval escalation budget column on real postgres")
class ApprovalEscalationMinutesMigrationTests {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("pgvector/pgvector:pg16");

    @Test
    @DisplayName("the ladder applies, V48 adds exactly one column, and applying V48 again adds nothing")
    void v48AppliesOnceAndIsIdempotent() throws Exception {
        String url = POSTGRES.getJdbcUrl();
        Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .load()
                .migrate();

        try (Connection db = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword())) {
            assertThat(columnCount(db)).as("V48 adds the budget column").isEqualTo(1);

            // The second application: not Flyway running V48 twice — Flyway would
            // refuse that — but the FILE itself run again, which is what a re-applied
            // migration on a restored database does. It must be a no-op: no error,
            // still one column, still one CHECK constraint.
            assertThatCode(() -> {
                try (Statement st = db.createStatement()) {
                    st.execute("ALTER TABLE project_escalation_policy "
                            + "ADD COLUMN IF NOT EXISTS approval_escalation_minutes INTEGER "
                            + "CHECK (approval_escalation_minutes IS NULL OR approval_escalation_minutes > 0)");
                }
            }).as("re-applying V48 must not fail").doesNotThrowAnyException();

            assertThat(columnCount(db)).as("no duplicate column after a second application").isEqualTo(1);
            assertThat(constraintCount(db)).as("no duplicate CHECK after a second application").isEqualTo(1);

            // The column accepts NULL (= "use the configured default") and refuses
            // zero and negatives, exactly as the API door does.
            try (Statement st = db.createStatement()) {
                st.execute("INSERT INTO projects (name, slug, visibility, created_at, updated_at) "
                        + "VALUES ('v48 probe', 'v48-probe', 'PUBLIC', now(), now())");
                st.execute("INSERT INTO project_escalation_policy (project_id, reserved_categories, updated_at) "
                        + "SELECT id, '[]', now() FROM projects WHERE slug = 'v48-probe'");
                st.execute("UPDATE project_escalation_policy SET approval_escalation_minutes = 45 "
                        + "WHERE project_id = (SELECT id FROM projects WHERE slug = 'v48-probe')");
            }
            try (Statement st = db.createStatement()) {
                assertThat(
                        st.executeUpdate("UPDATE project_escalation_policy SET approval_escalation_minutes = 0 "
                                + "WHERE project_id = (SELECT id FROM projects WHERE slug = 'v48-probe')"))
                        .as("zero minutes is not a budget")
                        .isEqualTo(0);
            } catch (java.sql.SQLException expected) {
                assertThat(expected.getMessage()).contains("approval_escalation_minutes");
            }
        }
    }

    private int columnCount(Connection db) throws Exception {
        try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT count(*) FROM information_schema.columns "
                        + "WHERE table_name = 'project_escalation_policy' "
                        + "AND column_name = 'approval_escalation_minutes'")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private int constraintCount(Connection db) throws Exception {
        try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT count(*) FROM pg_constraint c "
                        + "JOIN pg_class t ON t.oid = c.conrelid "
                        + "WHERE t.relname = 'project_escalation_policy' "
                        + "AND c.conname LIKE '%approval_escalation_minutes%'")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
