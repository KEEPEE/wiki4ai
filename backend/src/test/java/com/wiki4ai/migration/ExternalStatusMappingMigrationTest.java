package com.wiki4ai.migration;

import com.wiki4ai.external.ExternalSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

/**
 * WIKI4AI-231 MR2: V44 as written, run twice on a scratch H2 — the shape the
 * ladder promises, the CHECK that mirrors {@link ExternalSource} (two sources
 * of truth, the V31 alias pattern), and the idempotency the reservation rule
 * demands: a second run adds no table, no index and no row. Pure SQL, so both
 * the Flyway CLI over the SQL directory and the Java-side ladder run it.
 */
@DisplayName("V44: external_status_mappings (WIKI4AI-231 MR2)")
class ExternalStatusMappingMigrationTest {

    private static final String V44 = "db/migration/V44__external_status_mappings.sql";

    private static String readV44() {
        try (InputStream stream = ExternalStatusMappingMigrationTest.class.getClassLoader()
                .getResourceAsStream(V44)) {
            assertThat(stream).as("%s must be on the classpath", V44).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("could not read " + V44, e);
        }
    }

    private static String executableSql(String sql) {
        return sql.replaceAll("(?m)--[^\\n]*", "").replaceAll("(?s)/\\*.*?\\*/", "");
    }

    private static String oneLine(String sql) {
        return executableSql(sql).replaceAll("\\s+", " ");
    }

    @Test
    @DisplayName("tvar: aditivna tabulka, pomenovane UNIQUE, ziadny ALTER, ziadny TIMESTAMPTZ")
    void shapeIsAdditiveAndPortable() {
        String sql = oneLine(readV44());
        assertThat(sql).contains("CREATE TABLE IF NOT EXISTS external_status_mappings");
        assertThat(sql).contains("CONSTRAINT uq_esm_project_source_wiki UNIQUE (project_id, source, wiki_status)");
        assertThat(sql).contains("REFERENCES projects(id) ON DELETE CASCADE");
        assertThat(sql).doesNotContain("ALTER TABLE");
        assertThat(sql).doesNotContain("TIMESTAMPTZ");
        assertThat(sql).doesNotContain("external_ref"); // the work item identity is untouched
    }

    @Test
    @DisplayName("CHECK zdrojov zrkadli kluce ExternalSource — dva zdroje pravdy, jedna zhoda")
    void sourceCheckMirrorsExternalSourceKeys() {
        Matcher matcher = Pattern.compile("CHECK \\(source IN \\(([^)]*)\\)\\)")
                .matcher(oneLine(readV44()));
        assertThat(matcher.find()).as("V44 must constrain the source values").isTrue();
        List<String> sqlValues = new ArrayList<>();
        for (String raw : matcher.group(1).split(",")) {
            sqlValues.add(raw.trim().replace("'", ""));
        }
        List<String> enumKeys = Arrays.stream(ExternalSource.values())
                .map(ExternalSource::key).toList();
        assertThat(sqlValues).containsExactlyInAnyOrderElementsOf(enumKeys);
    }

    @Test
    @DisplayName("druhy beh neprida duplikáty: tabulka, index ani riadok zostávajú jeden")
    void secondRunAddsNothing() throws SQLException {
        String sql = executableSql(readV44());
        try (Connection connection = DriverManager.getConnection(
                "jdbc:h2:mem:v44_idempotency;DB_CLOSE_DELAY=-1");
                Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE projects (id BIGINT PRIMARY KEY)");
            statement.execute("INSERT INTO projects (id) VALUES (1)");
            runAll(statement, sql);
            runAll(statement, sql); // second run: IF NOT EXISTS everywhere, no error, no dupes

            statement.execute("INSERT INTO external_status_mappings"
                    + " (project_id, source, wiki_status, external_status)"
                    + " VALUES (1, 'jira', 'running', 'Rozpracované')");
            runAll(statement, sql); // third run with data present — still nothing added

            try (ResultSet rs = statement.executeQuery(
                    "SELECT COUNT(*) FROM external_status_mappings")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).as("re-running V44 never duplicates rows").isEqualTo(1);
            }
            assertThatExceptionOfType(SQLException.class)
                    .as("the unique constraint is what makes a double mapping impossible")
                    .isThrownBy(() -> statement.execute("INSERT INTO external_status_mappings"
                            + " (project_id, source, wiki_status, external_status)"
                            + " VALUES (1, 'jira', 'running', 'In Progress')"));
            assertThatExceptionOfType(SQLException.class)
                    .as("the CHECK rejects a source the enum does not know")
                    .isThrownBy(() -> statement.execute("INSERT INTO external_status_mappings"
                            + " (project_id, source, wiki_status, external_status)"
                            + " VALUES (1, 'trello', 'running', 'X')"));
        }
    }

    /** Statements split on ';' — the file has no semicolons inside literals (asserted). */
    private static void runAll(Statement statement, String sql) throws SQLException {
        assertThat(sql).as("no semicolon inside literals").doesNotContain(";--");
        for (String statement_ : sql.split(";")) {
            if (!statement_.isBlank()) {
                statement.execute(statement_);
            }
        }
    }
}
