package com.wiki4ai.migration;

import com.wiki4ai.model.ResourceAvailability;
import com.wiki4ai.model.ResourceOverride;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-251 MR1: assertions on the V43 migration file.
 *
 * <p>Same reason as every migration test here: the tests run on H2 with Flyway disabled,
 * so the SQL of V43 is never executed locally — it is first executed on dev, where the
 * postgres profile runs {@code ddl-auto: validate} and a type mismatch stops the backend
 * at startup. Reading the file is the only place its text is checked before deployment.
 *
 * <h2>The allocation</h2>
 * V43 was reserved on work item 6 (comment 1084) before the first commit carrying it
 * (D-104, D-105). V42 — the notification channels of WIKI4AI-233 — is already in main via
 * !109, which is what makes V43 legal under Flyway's {@code outOfOrder=false}: the ladder
 * is continuous, nothing has to be applied out of order.
 *
 * <h2>Aditive, and checked to be aditive</h2>
 * V43 creates two tables and one index. It alters nothing, and the migrations around it
 * still say what they were written to say — a rewritten version fails the next start on
 * .219 with a checksum mismatch, so "I only added a column to V25" is a production
 * outage, not a refactor.
 */
@DisplayName("V43: resource_availability + resource_overrides, neighbours untouched")
class ResourceAvailabilityMigrationTest {

    private static final String V43 =
            "db/migration/V43__create_resource_availability_and_overrides.sql";
    private static final String V42 = "db/migration/V42__create_notification_channels.sql";
    private static final String V25 = "db/migration/V25__create_resources_and_reservations.sql";
    private static final String V13 = "db/migration/V13__create_calendar.sql";

    private static String read(String resource) {
        try (InputStream stream = ResourceAvailabilityMigrationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertThat(stream).as("%s must be on the classpath", resource).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("could not read " + resource, e);
        }
    }

    private static boolean exists(String resource) {
        try (InputStream stream = ResourceAvailabilityMigrationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            return stream != null;
        } catch (IOException e) {
            throw new AssertionError("could not read " + resource, e);
        }
    }

    private static String executableSql(String sql) {
        String withoutLineComments = sql.replaceAll("(?m)--[^\\n]*", "");
        return withoutLineComments.replaceAll("(?s)/\\*.*?\\*/", "");
    }

    private static List<String> statements(String sql) {
        List<String> statements = new ArrayList<>();
        for (String part : executableSql(sql).split(";")) {
            String statement = part.trim();
            if (!statement.isEmpty()) {
                statements.add(statement.replaceAll("\\s+", " "));
            }
        }
        return statements;
    }

    private static List<String> matching(List<String> statements, String pattern) {
        Pattern compiled = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE);
        List<String> hits = new ArrayList<>();
        for (String statement : statements) {
            if (compiled.matcher(statement).find()) {
                hits.add(statement);
            }
        }
        return hits;
    }

    /** The body of one CREATE TABLE, as one line. */
    private static String table(String name) {
        List<String> creates = matching(statements(read(V43)),
                "^\\s*CREATE TABLE\\s+" + name + "\\b");
        assertThat(creates).as("CREATE TABLE %s", name).hasSize(1);
        return creates.get(0);
    }

    @Nested
    @DisplayName("V43 exists and is the availability migration")
    class Exists {

        @Test
        void v43IsOnTheClasspath() {
            assertThat(exists(V43))
                    .as("V43__create_resource_availability_and_overrides.sql")
                    .isTrue();
        }

        @Test
        void v43CreatesExactlyTwoTables() {
            List<String> creates = matching(statements(read(V43)), "^\\s*CREATE TABLE");
            assertThat(creates).hasSize(2);
            assertThat(creates).anyMatch(s -> s.contains("resource_availability"));
            assertThat(creates).anyMatch(s -> s.contains("resource_overrides"));
        }

        @Test
        void v43AltersNothingAndDropsNothing() {
            String sql = executableSql(read(V43));
            assertThat(sql).doesNotContainIgnoringCase("ALTER TABLE");
            assertThat(sql).doesNotContainIgnoringCase("DROP ");
        }

        @Test
        void v42IsAlreadyInMainSoTheLadderStaysContinuous() {
            // Flyway runs with outOfOrder=false. V43 may only sit on top of V42 because
            // V42 reached main first (!109); if it had not, this MR would be waiting for
            // it rather than shipping a version that cannot be applied.
            assertThat(exists(V42)).as("V42 (WIKI4AI-233 channels) must be in main").isTrue();
        }
    }

    @Nested
    @DisplayName("The constraints, each on one line (MigrationSqlSyntaxTest)")
    class Constraints {

        @Test
        void fourNamedCheckConstraintsAreDeclared() {
            String sql = executableSql(read(V43));
            assertThat(Pattern.compile("CONSTRAINT\\s+\\w+\\s+CHECK").matcher(sql).results().count())
                    .as("days non-empty, to_at > from_at, mode in (on, off), "
                            + "state in (open, closed)")
                    .isEqualTo(4);
        }

        @Test
        void anOverrideWindowMustEndAfterItStarts() {
            assertThat(table("resource_overrides")).containsPattern("to_at\\s*>\\s*from_at");
        }

        @Test
        void anOverrideDirectionIsOnOrOffInTheDatabaseToo() {
            // `mode` is the fact the schedule computation reads, so the database pins it
            // exactly like the entity does: a row whose direction is neither on nor off
            // is a row whose effect cannot be computed.
            String overrides = table("resource_overrides");
            assertThat(overrides).containsPattern("mode\\s+VARCHAR\\(8\\)\\s+NOT\\s+NULL");
            assertThat(overrides).containsPattern("mode\\s+IN\\s*\\(\\s*'on'\\s*,\\s*'off'\\s*\\)");
        }

        @Test
        void theDirectionAndTheActivityOfARowAreTwoSeparateConstraints() {
            // mode IN ('on','off') and state IN ('open','closed') are different facts and
            // each sits on its own line — one CONSTRAINT ... CHECK per line is also what
            // MigrationSqlSyntaxTest reads out of a CREATE TABLE body.
            List<String> lines = read(V43).lines()
                    .map(String::trim)
                    .filter(line -> line.startsWith("CONSTRAINT") && line.contains("CHECK"))
                    .toList();
            assertThat(lines).anyMatch(line -> line.contains("chk_resource_override_mode")
                    && line.contains("'on'") && line.contains("'off'"));
            assertThat(lines).anyMatch(line -> line.contains("chk_resource_override_state")
                    && line.contains("'open'") && line.contains("'closed'"));
            assertThat(lines).filteredOn(line -> line.contains("chk_resource_override_mode")
                    || line.contains("chk_resource_override_state")).hasSize(2);
        }

        @Test
        void anOverrideStateIsOpenOrClosedInTheDatabaseToo() {
            String overrides = table("resource_overrides");
            assertThat(overrides).containsPattern("state\\s+IN\\s*\\(\\s*'open'\\s*,\\s*'closed'\\s*\\)");
        }

        @Test
        void theEntityMirrorsEveryOverrideCheckIncludingMode() {
            // The test profile builds the schema from the entities (Flyway is off on H2),
            // so an invariant that exists only in the SQL is untestable — and a CHECK that
            // exists only on one side of the pair is an invariant that holds on dev and
            // nowhere else. The mode CHECK is therefore pinned on both sides.
            var checks = java.util.Arrays.stream(
                            ResourceOverride.class.getAnnotationsByType(
                                    org.hibernate.annotations.Check.class))
                    .collect(java.util.stream.Collectors.toMap(
                            org.hibernate.annotations.Check::name,
                            org.hibernate.annotations.Check::constraints));
            assertThat(checks)
                    .containsEntry("chk_resource_override_mode", "mode IN ('on', 'off')")
                    .containsEntry("chk_resource_override_state", "state IN ('open', 'closed')")
                    .containsEntry("chk_resource_override_window", "to_at > from_at");
        }

        @Test
        void anEmptyDaySetIsRefusedByTheDatabase() {
            assertThat(table("resource_availability"))
                    .containsPattern("length\\s*\\(\\s*days\\s*\\)\\s*>\\s*0");
        }

        @Test
        void theRecurringWindowIsNotConstrainedToOpenBeforeItCloses() {
            // 22:00-06:00 is a night shift. A CHECK of from_time < to_time would make the
            // most useful window in the story unrepresentable, so the absence of that
            // constraint is a decision and is pinned here.
            String availability = table("resource_availability");
            assertThat(availability).doesNotContainPattern("from_time\\s*<\\s*to_time");
        }

        @Test
        void oneSchedulePerResourceIsEnforcedByAUniqueKey() {
            assertThat(table("resource_availability"))
                    .containsPattern("UNIQUE\\s*\\(\\s*resource_id\\s*\\)");
        }

        @Test
        void bothTablesHangOffAResourceAndGoAwayWithIt() {
            for (String name : List.of("resource_availability", "resource_overrides")) {
                assertThat(table(name))
                        .as(name)
                        .containsPattern("resource_id\\s+BIGINT\\s+NOT\\s+NULL\\s+REFERENCES\\s+"
                                + "resources\\s*\\(\\s*id\\s*\\)\\s+ON\\s+DELETE\\s+CASCADE");
            }
        }
    }

    @Nested
    @DisplayName("Column types, because the postgres profile runs with validate")
    class ColumnTypes {

        @Test
        void noTimestampWithTimeZoneAnywhere() {
            // SPEC rule 11b: TIMESTAMPTZ maps to java.time.Instant, which no entity here
            // uses; Hibernate's validate would then refuse the schema at startup.
            assertThat(executableSql(read(V43))).doesNotContain("TIMESTAMPTZ");
        }

        @Test
        void overrideWindowsAreTimestampsAndTheEntityFieldsAreLocalDateTime() throws NoSuchFieldException {
            assertThat(table("resource_overrides"))
                    .containsPattern("from_at\\s+TIMESTAMP\\s+NOT\\s+NULL")
                    .containsPattern("to_at\\s+TIMESTAMP\\s+NOT\\s+NULL");
            assertThat(LocalDateTime.class)
                    .isEqualTo(ResourceOverride.class.getDeclaredField("fromAt").getType());
            assertThat(LocalDateTime.class)
                    .isEqualTo(ResourceOverride.class.getDeclaredField("toAt").getType());
        }

        @Test
        void theRecurringWindowIsATimeOfDayLikeCalendarEventsOfV13() {
            // TIME ↔ LocalTime is not a new mapping invented here: V13 put start_time and
            // end_time of calendar_events in the same shape and it has run on dev since.
            assertThat(executableSql(read(V13))).containsPattern("start_time\\s+TIME\\b");
            assertThat(table("resource_availability"))
                    .containsPattern("from_time\\s+TIME\\s+NOT\\s+NULL")
                    .containsPattern("to_time\\s+TIME\\s+NOT\\s+NULL");
        }

        @Test
        void theEntityMapsItsTimeFieldsToTheTypesTheColumnsHold() throws NoSuchFieldException {
            assertThat(LocalTime.class)
                    .isEqualTo(ResourceAvailability.class.getDeclaredField("fromTime").getType());
            assertThat(LocalTime.class)
                    .isEqualTo(ResourceAvailability.class.getDeclaredField("toTime").getType());
            assertThat(LocalDateTime.class)
                    .isEqualTo(ResourceAvailability.class.getDeclaredField("createdAt").getType());
            assertThat(LocalDateTime.class)
                    .isEqualTo(ResourceAvailability.class.getDeclaredField("updatedAt").getType());
        }

        @Test
        void theZoneIsStoredAsAnIanaIdAndNotAnOffset() {
            // An offset cannot answer what 07:00 meant in March; the zone id can.
            assertThat(table("resource_availability")).containsPattern("tz\\s+VARCHAR\\(64\\)\\s+NOT\\s+NULL");
        }
    }

    @Nested
    @DisplayName("The index the schedule computation needs")
    class Indexes {

        @Test
        void v43CreatesExactlyOneIndex() {
            assertThat(matching(statements(read(V43)), "^\\s*CREATE INDEX")).hasSize(1);
        }

        @Test
        void theIndexLeadsWithTheResourceAndCarriesTheExpiry() {
            List<String> indexes = matching(statements(read(V43)), "^\\s*CREATE INDEX");
            // "overrides of one resource that are not over yet" is the only read pattern
            // of the schedule computation.
            assertThat(indexes.get(0)).containsPattern(
                    "ON\\s+resource_overrides\\s*\\(\\s*resource_id\\s*,\\s*to_at\\s*\\)");
        }
    }

    @Nested
    @DisplayName("The neighbours are untouched")
    class NeighboursUntouched {

        @Test
        void v25StillCreatesResourcesAndReservations() {
            List<String> creates = matching(statements(read(V25)), "^\\s*CREATE TABLE");
            assertThat(creates).hasSize(2);
            assertThat(creates).anyMatch(s -> s.contains("resources"));
            assertThat(creates).anyMatch(s -> s.contains("reservations"));
        }

        @Test
        void v42StillCreatesItsOwnTablesAndNothingOfOurs() {
            String sql = executableSql(read(V42));
            assertThat(sql).doesNotContain("resource_availability");
            assertThat(sql).doesNotContain("resource_overrides");
        }

        @Test
        void v43IsClaimedExactlyOnce() throws IOException {
            // The same directory MigrationSqlSyntaxTest reads (the tests run from
            // backend/). Two files with one version stop Flyway at apply time.
            //
            // D-116 (director, 2026-11-23): the "nothing sits above" half is removed,
            // on purpose — a single card pinning the ladder frontier blocks the next
            // card. The frontier is guarded by the reservations on work item 6
            // (D-104, D-105) and by the duplicate guard doesNotHaveDuplicates() in
            // ProjectRoleAliasMigrationTest, not by this test. What stays is this
            // card's own invariant: V43 exists exactly once. For the record of order:
            // V43 (251, WI 6 comment 1084) landed via !112; V44 = 231 MR2 (WI 6
            // comments 1087/1092) via !111; V45 = 251 MR2 (WI 6 comment 1090, M2)
            // via !120; V46 = 225 MR2 (WI 6 comments 1096/1097) merges after !120,
            // which is what outOfOrder=false requires.
            List<String> files;
            try (var paths = java.nio.file.Files.list(
                    java.nio.file.Paths.get("src/main/resources/db/migration"))) {
                files = paths.map(path -> path.getFileName().toString())
                        .filter(name -> name.endsWith(".sql"))
                        .toList();
            }
            assertThat(files).filteredOn(name -> name.startsWith("V43__")).hasSize(1);
        }
    }

    @Nested
    @DisplayName("The entities declare no column the migration does not have")
    class EntityColumns {

        @Test
        void everyPersistentFieldOfTheTwoEntitiesHasAColumn() {
            for (Class<?> entity : List.of(ResourceAvailability.class, ResourceOverride.class)) {
                String create = table(entity == ResourceAvailability.class
                        ? "resource_availability" : "resource_overrides");
                for (Field field : entity.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    String column = camelToSnake(field.getName());
                    assertThat(create)
                            .as("%s.%s → column %s", entity.getSimpleName(), field.getName(), column)
                            .contains(column + " ");
                }
            }
        }

        private String camelToSnake(String name) {
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (Character.isUpperCase(c)) {
                    out.append('_').append(Character.toLowerCase(c));
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }
    }
}
