package com.wiki4ai.migration;

import com.wiki4ai.model.ActorAvailability;
import com.wiki4ai.model.ActorOverride;
import com.wiki4ai.model.ResourceAction;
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
 * WIKI4AI-251 MR2: assertions on the V45 migration file.
 *
 * <p>Same reason as every migration test here: the tests run on H2 with Flyway disabled,
 * so the SQL of V45 is never executed locally — it is first executed on dev, where the
 * postgres profile runs {@code ddl-auto: validate} and a type mismatch stops the backend
 * at startup. Reading the file is the only place its text is checked before deployment.
 *
 * <h2>The allocation</h2>
 * V45 was reserved on work item 6 (note 1087) before the first commit carrying it
 * (D-104, D-105) — as V44. It is V45 because 231 MR2 reached main carrying V44 first
 * and D-105 never touches a number that is already merged: the renumbering is the
 * rule working, not an exception to it, and it is the same move that took 231 MR2
 * from V43 to V44. V43 — the resource availability of WIKI4AI-251 MR1 — is in main
 * via !112, which is what keeps the ladder continuous under {@code outOfOrder=false}.
 *
 * <h2>Aditive, and checked to be aditive</h2>
 * V45 creates three tables and one index. It alters nothing, and V43 next to it still says
 * what it was written to say — a rewritten version fails the next start on .219 with a
 * checksum mismatch, so "I only added a column to V43" is a production outage, not a
 * refactor.
 */
@DisplayName("V45: resource_actions + actor_availability/overrides, neighbours untouched")
class DeclaredActionsMigrationTest {

    private static final String V45 =
            "db/migration/V45__create_resource_actions_and_actor_availability.sql";
    private static final String V43 =
            "db/migration/V43__create_resource_availability_and_overrides.sql";
    private static final String V25 = "db/migration/V25__create_resources_and_reservations.sql";
    private static final String V13 = "db/migration/V13__create_calendar.sql";

    private static String read(String resource) {
        try (InputStream stream = DeclaredActionsMigrationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertThat(stream).as("%s must be on the classpath", resource).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("could not read " + resource, e);
        }
    }

    private static boolean exists(String resource) {
        try (InputStream stream = DeclaredActionsMigrationTest.class.getClassLoader()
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

    /** The body of one CREATE TABLE of V45, as one line. */
    private static String table(String name) {
        List<String> creates = matching(statements(read(V45)),
                "^\\s*CREATE TABLE\\s+" + name + "\\b");
        assertThat(creates).as("CREATE TABLE %s", name).hasSize(1);
        return creates.get(0);
    }

    @Nested
    @DisplayName("V45 exists and is the actions + actor availability migration")
    class Exists {

        @Test
        void v44IsOnTheClasspath() {
            assertThat(exists(V45))
                    .as("V45__create_resource_actions_and_actor_availability.sql")
                    .isTrue();
        }

        @Test
        void v44CreatesExactlyThreeTables() {
            List<String> creates = matching(statements(read(V45)), "^\\s*CREATE TABLE");
            assertThat(creates).hasSize(3);
            assertThat(creates).anyMatch(s -> s.contains("resource_actions"));
            assertThat(creates).anyMatch(s -> s.contains("actor_availability"));
            assertThat(creates).anyMatch(s -> s.contains("actor_overrides"));
        }

        @Test
        void v44AltersNothingAndDropsNothing() {
            String sql = executableSql(read(V45));
            assertThat(sql).doesNotContainIgnoringCase("ALTER TABLE");
            assertThat(sql).doesNotContainIgnoringCase("DROP ");
        }

        @Test
        void v43IsAlreadyInMainSoTheLadderStaysContinuous() {
            // Flyway runs with outOfOrder=false. V45 may only sit on top of V43 because
            // V43 reached main first (!112); if it had not, this MR would be waiting for
            // it rather than shipping a version that cannot be applied.
            assertThat(exists(V43)).as("V43 (WIKI4AI-251 MR1) must be in main").isTrue();
        }
    }

    @Nested
    @DisplayName("The constraints, each on one line (MigrationSqlSyntaxTest)")
    class Constraints {

        @Test
        void sixNamedCheckConstraintsAreDeclared() {
            String sql = executableSql(read(V45));
            assertThat(Pattern.compile("CONSTRAINT\\s+\\w+\\s+CHECK").matcher(sql).results().count())
                    .as("direction in (start, stop), kind in (wol, command, webhook), "
                            + "days non-empty, to_at > from_at, mode in (on, off), "
                            + "state in (open, closed)")
                    .isEqualTo(6);
        }

        @Test
        void everyCheckSitsOnItsOwnLine() {
            // MigrationSqlSyntaxTest reads a CREATE TABLE body line by line and accepts a
            // line only when it is a column or ONE named constraint. A CHECK split across
            // two lines is the same class of error V33 let through to dev.
            List<String> lines = read(V45).lines()
                    .map(String::trim)
                    .filter(line -> line.startsWith("CONSTRAINT") && line.contains("CHECK"))
                    .toList();
            assertThat(lines).hasSize(6);
            assertThat(lines).allMatch(line -> line.endsWith(",") || line.endsWith(")"));
        }

        @Test
        void anActionEdgeIsStartOrStopInTheDatabaseToo() {
            assertThat(table("resource_actions"))
                    .containsPattern("direction\\s+VARCHAR\\(8\\)\\s+NOT\\s+NULL")
                    .containsPattern("direction\\s+IN\\s*\\(\\s*'start'\\s*,\\s*'stop'\\s*\\)");
        }

        @Test
        void anActionKindIsClosedInTheDatabaseBecauseEveryKindHasAPayloadRule() {
            // The vocabulary is closed on purpose: a kind is only addable together with the
            // adapter rule that executes it, and wiki has no such rule. A CHECK is what
            // stops a row that names an action nothing can perform.
            assertThat(table("resource_actions"))
                    .containsPattern("kind\\s+VARCHAR\\(16\\)\\s+NOT\\s+NULL")
                    .containsPattern("kind\\s+IN\\s*\\(\\s*'wol'\\s*,\\s*'command'\\s*,"
                            + "\\s*'webhook'\\s*\\)");
        }

        @Test
        void oneActionPerEdgeOfOneResourceIsEnforcedByAUniqueKey() {
            // The whole point of PUT replacing both directions is that an edge has at most
            // one action. Without this key, two rows for ('start') would make due-actions
            // report two different things to do at the same boundary.
            assertThat(table("resource_actions"))
                    .containsPattern("UNIQUE\\s*\\(\\s*resource_id\\s*,\\s*direction\\s*\\)");
        }

        @Test
        void anEmptyDaySetIsRefusedByTheDatabase() {
            assertThat(table("actor_availability"))
                    .containsPattern("length\\s*\\(\\s*days\\s*\\)\\s*>\\s*0");
        }

        @Test
        void anActorOverrideWindowMustEndAfterItStarts() {
            assertThat(table("actor_overrides")).containsPattern("to_at\\s*>\\s*from_at");
        }

        @Test
        void theActorOverrideCarriesTheSameThreeChecksAsTheResourceOne() {
            // Same facts, same names with the actor prefix: two spellings of "an override is
            // on or off, open or closed, and ends after it starts" is how one of the two
            // stops being enforced.
            List<String> lines = read(V45).lines()
                    .map(String::trim)
                    .filter(line -> line.startsWith("CONSTRAINT") && line.contains("CHECK"))
                    .toList();
            assertThat(lines).anyMatch(line -> line.contains("chk_actor_override_window")
                    && line.contains("to_at > from_at"));
            assertThat(lines).anyMatch(line -> line.contains("chk_actor_override_mode")
                    && line.contains("'on'") && line.contains("'off'"));
            assertThat(lines).anyMatch(line -> line.contains("chk_actor_override_state")
                    && line.contains("'open'") && line.contains("'closed'"));
        }

        @Test
        void oneSchedulePerActorIsEnforcedByAUniqueKey() {
            assertThat(table("actor_availability"))
                    .containsPattern("UNIQUE\\s*\\(\\s*actor_id\\s*\\)");
        }

        @Test
        void theRecurringWindowIsNotConstrainedToOpenBeforeItCloses() {
            // 22:00-06:00 is a night shift, for an actor exactly as for a resource. The
            // absence of that constraint is a decision and is pinned here.
            assertThat(table("actor_availability"))
                    .doesNotContainPattern("from_time\\s*<\\s*to_time");
        }

        @Test
        void actionsHangOffAResourceAndActorTablesHangOffAnActorAndGoAwayWithThem() {
            assertThat(table("resource_actions"))
                    .containsPattern("resource_id\\s+BIGINT\\s+NOT\\s+NULL\\s+REFERENCES\\s+"
                            + "resources\\s*\\(\\s*id\\s*\\)\\s+ON\\s+DELETE\\s+CASCADE");
            for (String name : List.of("actor_availability", "actor_overrides")) {
                assertThat(table(name))
                        .as(name)
                        .containsPattern("actor_id\\s+BIGINT\\s+NOT\\s+NULL\\s+REFERENCES\\s+"
                                + "actors\\s*\\(\\s*id\\s*\\)\\s+ON\\s+DELETE\\s+CASCADE");
            }
        }

        @Test
        void everyEntityMirrorsItsChecksAsAnnotationsBecauseTheTestSchemaComesFromTheEntities() {
            // Flyway is off on H2, so a CHECK that exists only in SQL is untestable here and
            // holds on dev alone. Each name therefore appears twice, and this test is what
            // keeps the two copies from drifting.
            assertThat(checksOf(ResourceAction.class))
                    .containsEntry("chk_resource_actions_direction",
                            "direction IN ('start', 'stop')")
                    .containsEntry("chk_resource_actions_kind",
                            "kind IN ('wol', 'command', 'webhook')");
            assertThat(checksOf(ActorOverride.class))
                    .containsEntry("chk_actor_override_window", "to_at > from_at")
                    .containsEntry("chk_actor_override_mode", "mode IN ('on', 'off')")
                    .containsEntry("chk_actor_override_state", "state IN ('open', 'closed')");
            assertThat(checksOf(ActorAvailability.class))
                    .containsEntry("chk_actor_availability_days", "length(days) > 0");
        }

        private java.util.Map<String, String> checksOf(Class<?> entity) {
            return java.util.Arrays.stream(
                            entity.getAnnotationsByType(org.hibernate.annotations.Check.class))
                    .collect(java.util.stream.Collectors.toMap(
                            org.hibernate.annotations.Check::name,
                            org.hibernate.annotations.Check::constraints));
        }
    }

    @Nested
    @DisplayName("The payload is TEXT, and that is a decision with a reason")
    class PayloadColumn {

        @Test
        void theActionPayloadIsTextAndNotJsonb() {
            // The card proposed `payload jsonb`. It cannot be used: H2 2.2.224 — the test
            // profile, whose schema Hibernate builds from the entities because Flyway is off
            // there — does not know the JSONB type at all (verified against it directly:
            // "Unknown data type: JSONB"), and a jsonb column against a String-mapped entity
            // would fail ddl-auto: validate on dev. V41 refused the same proposal for the
            // same reason, and work_item_comments.payload (V22) is TEXT for the same reason
            // one more time. The validation that jsonb would have given is done in the
            // service, per kind, and the stored text is canonical JSON.
            assertThat(table("resource_actions"))
                    .containsPattern("payload\\s+TEXT")
                    .doesNotContainIgnoringCase("jsonb");
        }

        @Test
        void theEntityMapsThePayloadToAStringWithTEXT() throws NoSuchFieldException {
            assertThat(String.class)
                    .isEqualTo(ResourceAction.class.getDeclaredField("payload").getType());
            var column = ResourceAction.class.getDeclaredField("payload")
                    .getAnnotation(jakarta.persistence.Column.class);
            assertThat(column).isNotNull();
            assertThat(column.columnDefinition()).isEqualTo("TEXT");
        }
    }

    @Nested
    @DisplayName("Column types, because the postgres profile runs with validate")
    class ColumnTypes {

        @Test
        void noTimestampWithTimeZoneAnywhere() {
            // SPEC rule 11b: TIMESTAMPTZ maps to java.time.Instant, which no entity here
            // uses; Hibernate's validate would then refuse the schema at startup.
            assertThat(executableSql(read(V45))).doesNotContain("TIMESTAMPTZ");
        }

        @Test
        void actorOverrideWindowsAreTimestampsAndTheEntityFieldsAreLocalDateTime()
                throws NoSuchFieldException {
            assertThat(table("actor_overrides"))
                    .containsPattern("from_at\\s+TIMESTAMP\\s+NOT\\s+NULL")
                    .containsPattern("to_at\\s+TIMESTAMP\\s+NOT\\s+NULL");
            assertThat(LocalDateTime.class)
                    .isEqualTo(ActorOverride.class.getDeclaredField("fromAt").getType());
            assertThat(LocalDateTime.class)
                    .isEqualTo(ActorOverride.class.getDeclaredField("toAt").getType());
        }

        @Test
        void theRecurringWindowIsATimeOfDayLikeV13AndV43() {
            // TIME ↔ LocalTime is the third table using it: V13 for calendar_events, V43 for
            // resource_availability, V45 for actor_availability. One shape, one mapping.
            assertThat(executableSql(read(V13))).containsPattern("start_time\\s+TIME\\b");
            assertThat(executableSql(read(V43))).containsPattern("from_time\\s+TIME\\b");
            assertThat(table("actor_availability"))
                    .containsPattern("from_time\\s+TIME\\s+NOT\\s+NULL")
                    .containsPattern("to_time\\s+TIME\\s+NOT\\s+NULL");
        }

        @Test
        void theActorEntitiesMapTheirTimeFieldsToTheTypesTheColumnsHold()
                throws NoSuchFieldException {
            assertThat(LocalTime.class)
                    .isEqualTo(ActorAvailability.class.getDeclaredField("fromTime").getType());
            assertThat(LocalTime.class)
                    .isEqualTo(ActorAvailability.class.getDeclaredField("toTime").getType());
            assertThat(LocalDateTime.class)
                    .isEqualTo(ActorAvailability.class.getDeclaredField("createdAt").getType());
            assertThat(LocalDateTime.class)
                    .isEqualTo(ActorAvailability.class.getDeclaredField("updatedAt").getType());
            assertThat(LocalDateTime.class)
                    .isEqualTo(ResourceAction.class.getDeclaredField("createdAt").getType());
            assertThat(LocalDateTime.class)
                    .isEqualTo(ResourceAction.class.getDeclaredField("updatedAt").getType());
        }

        @Test
        void theZoneIsStoredAsAnIanaIdAndNotAnOffset() {
            // An offset cannot answer what 07:00 meant in March; the zone id can. Same rule
            // and same width as V43, because the same calculator reads both.
            assertThat(table("actor_availability"))
                    .containsPattern("tz\\s+VARCHAR\\(64\\)\\s+NOT\\s+NULL");
        }
    }

    @Nested
    @DisplayName("The index the schedule computation needs")
    class Indexes {

        @Test
        void v44CreatesExactlyOneIndex() {
            assertThat(matching(statements(read(V45)), "^\\s*CREATE INDEX")).hasSize(1);
        }

        @Test
        void theIndexLeadsWithTheActorAndCarriesTheExpiry() {
            // "overrides of one actor that are not over yet" is the only read pattern of the
            // schedule computation and of the claim gate. The UNIQUE key of
            // actor_availability already serves the other one.
            List<String> indexes = matching(statements(read(V45)), "^\\s*CREATE INDEX");
            assertThat(indexes.get(0)).containsPattern(
                    "ON\\s+actor_overrides\\s*\\(\\s*actor_id\\s*,\\s*to_at\\s*\\)");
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
        void v43StillSaysWhatItWasWrittenToSay() {
            // V45 reads V43's shape but does not touch it. A rewritten V43 fails the next
            // start on .219 with a Flyway checksum mismatch — the ladder is append-only.
            List<String> creates = matching(statements(read(V43)), "^\\s*CREATE TABLE");
            assertThat(creates).hasSize(2);
            assertThat(creates).anyMatch(s -> s.contains("resource_availability"));
            assertThat(creates).anyMatch(s -> s.contains("resource_overrides"));
            String sql = executableSql(read(V43));
            assertThat(sql).doesNotContain("resource_actions");
            assertThat(sql).doesNotContain("actor_availability");
        }

        @Test
        void v45IsClaimedExactlyOnce() throws IOException {
            // The same directory MigrationSqlSyntaxTest reads (the tests run from
            // backend/). Two files with one version stop Flyway at apply time.
            //
            // D-116 (director, 2026-11-23): the "nothing sits above V45" half of this
            // test is removed, on purpose. A single card's test pinning the ladder
            // frontier made the next card (225 MR2, V46 — reserved on WI 6 comment
            // 1097 by the director) fail in CI for no defect of its own. The frontier
            // is guarded by the reservations on work item 6 (D-104, D-105) and by the
            // duplicate guard doesNotHaveDuplicates() in ProjectRoleAliasMigrationTest
            // — not by whichever card wrote its assertion last. What stays is the
            // part that is this card's own invariant: V45 exists exactly once.
            List<String> files;
            try (var paths = java.nio.file.Files.list(
                    java.nio.file.Paths.get("src/main/resources/db/migration"))) {
                files = paths.map(path -> path.getFileName().toString())
                        .filter(name -> name.endsWith(".sql"))
                        .toList();
            }
            assertThat(files).filteredOn(name -> name.startsWith("V45__")).hasSize(1);
        }
    }

    @Nested
    @DisplayName("The entities declare no column the migration does not have")
    class EntityColumns {

        @Test
        void everyPersistentFieldOfTheThreeEntitiesHasAColumn() {
            for (Class<?> entity : List.of(ResourceAction.class, ActorAvailability.class,
                    ActorOverride.class)) {
                String create = table(entity == ResourceAction.class ? "resource_actions"
                        : entity == ActorAvailability.class ? "actor_availability"
                        : "actor_overrides");
                for (Field field : entity.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers())) {
                        continue;
                    }
                    String column = camelToSnake(field.getName());
                    assertThat(create)
                            .as("%s.%s → column %s", entity.getSimpleName(), field.getName(),
                                    column)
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
