package com.wiki4ai.migration;

import com.wiki4ai.model.Actor;
import jakarta.persistence.Column;
import org.hibernate.annotations.Check;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WIKI4AI-224: the runtime profile of an agent — V39 and the Java that must agree with it.
 *
 * <p>The suite runs on H2 with Flyway disabled and builds its schema from the entities, so
 * the SQL of V39 is never executed by a Spring test. Two failures follow from that, and only
 * a replay catches them: a statement the database cannot parse, and a migration that stops
 * being applicable to a database that already sits at the head of the ladder. So the chain
 * runs twice here — from zero, and on a database where everything below V39 has already run
 * and holds rows. Editing a migration that has already been applied fails the next start with
 * {@code Migration checksum mismatch}; the CI job {@code migrate-postgres} replays those two
 * revisions against Postgres and nothing else does, so this class is the local copy of that
 * job.
 *
 * <p>The second revision replays the ladder as main has it: V15 → V17 → V23 → V33 → V34 →
 * V35 → V36 → V37 → V38, and only then V39. It does not stop at V33 — the head of the ladder
 * in main is V38, and a replay that stops at V33 describes a database nobody builds from
 * zero anymore. V34 through V38 do not touch {@code actors} beyond what V39 adds; they are
 * replayed because they are what the database this migration lands on already contains, and
 * their text is pinned here so a branch that rewrote one of them fails here instead of
 * breaking the Flyway checksum on dev.
 *
 * <p>Not covered: the whole ladder V1..V38 — V10 does {@code CREATE EXTENSION vector} and
 * later migrations carry PL/pgSQL triggers. Only the migrations below V39 that this chain can
 * execute on H2 are replayed; the end-to-end Flyway replay stays with {@code migrate-postgres}.
 */
@DisplayName("V39: runtime profil agenta (WIKI4AI-224)")
class ActorRuntimeProfileMigrationTest {

    private static final String V15 = "db/migration/V15__create_actors.sql";
    private static final String V17 = "db/migration/V17__actor_presence.sql";
    private static final String V23 = "db/migration/V23__add_actor_inbox_marker.sql";
    private static final String V33 = "db/migration/V33__add_actor_wake_config_and_delivery_log.sql";
    // The head of the ladder as main has it. V39 lands after these five.
    private static final String V34 = "db/migration/V34__create_work_item_dependencies_and_campaigns.sql";
    private static final String V35 = "db/migration/V35__create_work_item_comment_mentions.sql";
    private static final String V36 = "db/migration/V36__add_project_definition_of_done.sql";
    private static final String V37 = "db/migration/V37__add_wake_secret_ciphertext.sql";
    private static final String V38 = "db/migration/V38__add_work_item_touches.sql";
    private static final String V39 = "db/migration/V39__add_actor_runtime_profile.sql";

    /** The six columns of the card, in the order V39 adds them. */
    private static final List<String> COLUMNS = List.of(
            "harness_type", "endpoint", "model", "context_window", "capacity", "session_ref");

    private static String read(String resource) {
        try (InputStream stream = ActorRuntimeProfileMigrationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertThat(stream).as("%s must be on the classpath", resource).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("could not read " + resource, e);
        }
    }

    /** The file without comments, so prose in a header cannot satisfy an assertion. */
    private static String executableSql(String sql) {
        return sql.replaceAll("(?m)--[^\\n]*", "").replaceAll("(?s)/\\*.*?\\*/", "");
    }

    /** The statements V39 hands to the database, in order, whitespace normalized. */
    private static List<String> statements(String sql) {
        List<String> out = new ArrayList<>();
        for (String part : executableSql(sql).split(";")) {
            if (!part.isBlank()) {
                out.add(part.trim().replaceAll("\\s+", " "));
            }
        }
        return out;
    }

    // ── What the migration says ───────────────────────────────────────────────

    @Test
    @DisplayName("šesť stĺpcov a jedna menovaná CHECK, a nič viac")
    void exactlySixColumnsAndOneConstraint() {
        List<String> statements = statements(read(V39));
        assertThat(statements).hasSize(7);
        for (String column : COLUMNS) {
            assertThat(statements)
                    .as("V39 adds %s in a statement of its own", column)
                    .anyMatch(s -> s.matches("(?i)ALTER TABLE actors ADD COLUMN " + column + " \\S+.*"));
        }
        assertThat(statements)
                .contains("ALTER TABLE actors ADD COLUMN capacity INTEGER NOT NULL DEFAULT 1",
                        "ALTER TABLE actors ADD CONSTRAINT chk_actors_capacity CHECK (capacity >= 1)");
    }

    @Test
    @DisplayName("aditívne: žiadny prepis riadkov, žiadna tabuľka, žiadny DROP, nič iné ako actors")
    void additiveOnly() {
        assertThat(executableSql(read(V39)).toUpperCase())
                .doesNotContain("UPDATE ", "DELETE ", "INSERT ", "DROP", "CREATE TABLE", "CREATE INDEX");
        assertThat(statements(read(V39)))
                .allMatch(s -> s.toUpperCase().startsWith("ALTER TABLE ACTORS"));
    }

    @Test
    @DisplayName("harness_type je voľný reťazec: žiadny zoznam povolených harnessov")
    void harnessTypeIsNotConstrained() {
        List<String> checks = statements(read(V39)).stream()
                .filter(s -> s.toUpperCase().contains("CHECK")).toList();
        assertThat(checks).as("the only CHECK of V39 is the capacity invariant").hasSize(1);
        assertThat(checks.get(0)).contains("capacity >= 1");
        assertThat(executableSql(read(V39)))
                .as("a CHECK over harness_type would put a harness name into the schema")
                .doesNotContainIgnoringCase("harness_type IN");
    }

    @Test
    @DisplayName("žiadny časový stĺpec (SPEC rule 11b) a pod V39 sa nič neprepisuje")
    void addsNoTimeColumnAndTheLadderBelowIsUntouched() {
        assertThat(executableSql(read(V39))).doesNotContainIgnoringCase("TIMESTAMP");
        // Everything below V39 is somebody else's file. Its text is pinned here because a
        // rewritten migration fails the next start on dev with a checksum mismatch, and this
        // branch has to be the place where that shows up.
        assertThat(executableSql(read(V33)))
                .contains("CREATE TABLE actor_wake_configs", "chk_actor_wake_window");
        assertThat(executableSql(read(V34)))
                .contains("CREATE TABLE work_item_dependencies", "CREATE TABLE campaigns");
        assertThat(executableSql(read(V35)))
                .contains("CREATE TABLE work_item_comment_mentions");
        assertThat(executableSql(read(V36)))
                .contains("ALTER TABLE projects ADD COLUMN definition_of_done VARCHAR(255)");
        assertThat(executableSql(read(V37)))
                .contains("ALTER TABLE actor_wake_configs ADD COLUMN secret_ciphertext VARCHAR(1024)");
        assertThat(executableSql(read(V38)))
                .contains("ALTER TABLE work_items ADD COLUMN touches VARCHAR(1024)");
    }

    @Test
    @DisplayName("entita mapuje stĺpce V39 a zrkadlí jeho CHECK — inak sa na H2 nedá otestovať")
    void theEntityAgreesWithTheDdl() {
        Map<String, String> fieldToColumn = Map.of(
                "harnessType", "harness_type", "endpoint", "endpoint", "model", "model",
                "contextWindow", "context_window", "capacity", "capacity",
                "sessionRef", "session_ref");
        for (Map.Entry<String, String> entry : fieldToColumn.entrySet()) {
            try {
                Field field = Actor.class.getDeclaredField(entry.getKey());
                Column column = field.getAnnotation(Column.class);
                assertThat(column).as("%s is an explicit @Column", entry.getKey()).isNotNull();
                assertThat(column.name()).isEqualTo(entry.getValue());
            } catch (NoSuchFieldException e) {
                throw new AssertionError("Actor has no field " + entry.getKey(), e);
            }
        }
        Check check = Actor.class.getAnnotation(Check.class);
        assertThat(check)
                .as("the test schema comes from the entities; without @Check no test in this "
                        + "suite could ever see the capacity invariant of V39")
                .isNotNull();
        assertThat(check.name()).isEqualTo("chk_actors_capacity");
        assertThat(String.join(" AND ", check.constraints())).isEqualTo("capacity >= 1");
    }

    // ── The replay: both revisions ────────────────────────────────────────────

    /**
     * Its own named H2, not the {@code testdb} the Spring contexts share: this class
     * creates and drops the real {@code actors} table, which would take the schema out
     * from under every cached context (WIKI4AI-169).
     */
    private static final String JDBC_URL = "jdbc:h2:mem:v39runtimeprofile;DB_CLOSE_DELAY=-1";

    private Connection connection;

    @BeforeEach
    void openDatabase() throws SQLException {
        connection = DriverManager.getConnection(JDBC_URL, "sa", "");
        try (Statement st = connection.createStatement()) {
            st.execute("DROP ALL OBJECTS");
            // V15 references users(id); V34 and V35 reference work_items(id),
            // work_item_comments(id) and users(id). These are those tables reduced to what
            // the reference needs — users and projects are V1, work_items is V20 and
            // work_item_comments is V22, and none of their own DDL can run on H2 (see the
            // class javadoc). A reference target is all the replay of V34..V36 needs.
            st.execute("CREATE TABLE users (id BIGSERIAL PRIMARY KEY,"
                    + " username VARCHAR(255) NOT NULL UNIQUE)");
            st.execute("CREATE TABLE projects (id BIGSERIAL PRIMARY KEY,"
                    + " name VARCHAR(255) NOT NULL UNIQUE)");
            st.execute("CREATE TABLE work_items (id BIGSERIAL PRIMARY KEY,"
                    + " title VARCHAR(255) NOT NULL)");
            st.execute("CREATE TABLE work_item_comments (id BIGSERIAL PRIMARY KEY,"
                    + " work_item_id BIGINT NOT NULL)");
        }
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.execute("DROP ALL OBJECTS");
        }
        connection.close();
    }

    /** One migration file, statement by statement, as Flyway hands it over. */
    private void apply(String resource) throws SQLException {
        for (String statement : statements(read(resource))) {
            try (Statement st = connection.createStatement()) {
                st.execute(statement);
            }
        }
    }

    /** The schema as V38 leaves it: the head of the ladder in main today. */
    private void upToV38() throws SQLException {
        apply(V15);
        apply(V17);
        apply(V23);
        apply(V33);
        apply(V34);
        apply(V35);
        apply(V36);
        apply(V37);
        apply(V38);
    }

    @Nested
    @DisplayName("prehranie: od nuly")
    class FromZero {

        @Test
        @DisplayName("V15 → V17 → V23 → V33 → V34 → V35 → V36 → V37 → V38 → V39 prejde bez chyby")
        void theWholeActorsChainApplies() throws SQLException {
            upToV38();
            apply(V39);

            List<String> names = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery("SELECT * FROM actors")) {
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    names.add(rs.getMetaData().getColumnName(i).toLowerCase());
                }
            }
            assertThat(names).containsAll(COLUMNS);
        }
    }

    @Nested
    @DisplayName("prehranie: DB, kde už beží V38")
    class OnTopOfV38 {

        @Test
        @DisplayName("riadok z éry pred V39 dostane capacity=1, inak ostáva nedotknutý")
        void legacyRowsSurviveTheAlter() throws SQLException {
            upToV38();
            // A row written by the image running today: it cannot name a column that
            // does not exist yet.
            try (Statement st = connection.createStatement()) {
                st.execute("INSERT INTO actors (handle, kind, status, presence_status)"
                        + " VALUES ('legacy-agent', 'agent', 'active', 'idle')");
            }

            apply(V39);

            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery("SELECT capacity, harness_type, context_window,"
                         + " session_ref FROM actors WHERE handle = 'legacy-agent'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt("capacity"))
                        .as("DEFAULT 1 fills the row without an UPDATE over existing rows")
                        .isEqualTo(1);
                assertThat(rs.getObject("harness_type")).isNull();
                assertThat(rs.getObject("context_window")).isNull();
                assertThat(rs.getObject("session_ref")).isNull();
            }
        }

        @Test
        @DisplayName("INSERT bez nových stĺpcov prechádza aj po V39 — rollback image nespadne")
        void anOldImageStillInsertsAfterV39() throws SQLException {
            upToV38();
            apply(V39);

            try (Statement st = connection.createStatement()) {
                st.execute("INSERT INTO actors (handle, kind, status, presence_status)"
                        + " VALUES ('old-image-agent', 'agent', 'active', 'idle')");
            }
        }

        @Test
        @DisplayName("capacity < 1 odmietne databáza, nie len Java")
        void theCheckIsEnforcedByTheDatabase() throws SQLException {
            upToV38();
            apply(V39);

            assertThatThrownBy(() -> {
                try (Statement st = connection.createStatement()) {
                    st.execute("INSERT INTO actors (handle, kind, status, presence_status, capacity)"
                            + " VALUES ('zero-agent', 'agent', 'active', 'idle', 0)");
                }
            }).isInstanceOf(SQLException.class);
        }

        @Test
        @DisplayName("typy a nullabilita stĺpcov zodpovedajú entite")
        void columnTypesAndNullability() throws SQLException {
            upToV38();
            apply(V39);

            // H2 2.x reports the standard name, so VARCHAR arrives as CHARACTER VARYING.
            Map<String, String> expectedType = Map.of(
                    "harness_type", "CHARACTER VARYING", "endpoint", "CHARACTER VARYING",
                    "model", "CHARACTER VARYING", "context_window", "INTEGER",
                    "capacity", "INTEGER", "session_ref", "CHARACTER VARYING");
            DatabaseMetaData meta = connection.getMetaData();
            for (String column : COLUMNS) {
                try (ResultSet rs = meta.getColumns(null, null, "ACTORS", column.toUpperCase())) {
                    assertThat(rs.next()).as("column %s exists after V39", column).isTrue();
                    assertThat(rs.getString("TYPE_NAME"))
                            .as("%s has the type V39 declares", column)
                            .isEqualTo(expectedType.get(column));
                    assertThat(rs.getString("IS_NULLABLE"))
                            .as("%s is NOT NULL exactly where the entity says nullable = false", column)
                            .isEqualTo("capacity".equals(column) ? "NO" : "YES");
                }
            }
        }
    }
}
