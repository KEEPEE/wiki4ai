package com.wiki4ai.migration;

import com.wiki4ai.model.ResourceActionResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-251 part E: assertions on the V47 migration file.
 *
 * <p>Same reason as every migration test here: the tests run on H2 with Flyway disabled,
 * so the SQL of V47 is never executed locally — it is first executed on dev, where the
 * postgres profile runs {@code ddl-auto: validate} and a type mismatch stops the backend
 * at startup. Reading the file is the only place its text is checked before deployment.
 *
 * <h2>The allocation</h2>
 * V46 (225 MR2, wake-delivery idempotency) is in main; V47 is this card's number, set by
 * the director on top of it. The ladder is continuous under {@code outOfOrder=false}
 * because V47 sits directly above the frontier, and the next free number is V48.
 *
 * <h2>What this table is, and what it is not</h2>
 * It is a log written by the adapter, not a second declaration. The distinction decides
 * two things that look like omissions: there is no UNIQUE key across
 * (resource, direction, boundary) — one boundary legitimately appears twice, once as
 * {@code ok} and once as {@code skipped_duplicate}, and that second row is the evidence
 * that the adapter's deduplication works — and nothing in the codebase reads a status
 * and acts on it. A row here is a sentence received from a host.
 */
@DisplayName("V47: resource_action_results — a log, with the vocabularies the adapter speaks")
class ActionResultMigrationTest {

    private static final String V47 = "db/migration/V47__create_resource_action_results.sql";
    private static final String V46 = "db/migration/V46__wake_delivery_idempotency.sql";
    private static final String V45 =
            "db/migration/V45__create_resource_actions_and_actor_availability.sql";
    private static final String V25 = "db/migration/V25__create_resources_and_reservations.sql";

    private static String read(String resource) {
        try (InputStream stream = ActionResultMigrationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertThat(stream).as("%s must be on the classpath", resource).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("could not read " + resource, e);
        }
    }

    private static boolean exists(String resource) {
        try (InputStream stream = ActionResultMigrationTest.class.getClassLoader()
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

    /** The body of the CREATE TABLE of V47, as one line. */
    private static String table() {
        List<String> creates = matching(statements(read(V47)),
                "^\\s*CREATE TABLE\\s+resource_action_results\\b");
        assertThat(creates).hasSize(1);
        return creates.get(0);
    }

    @Nested
    @DisplayName("V47 exists and is the action-results migration")
    class Exists {

        @Test
        void v47IsOnTheClasspath() {
            assertThat(exists(V47)).as("V47__create_resource_action_results.sql").isTrue();
        }

        @Test
        void v47CreatesExactlyOneTable() {
            List<String> creates = matching(statements(read(V47)), "^\\s*CREATE TABLE");
            assertThat(creates).hasSize(1);
            assertThat(creates.get(0)).contains("resource_action_results");
        }

        @Test
        void v47AltersNothingAndDropsNothing() {
            // Additive, and checked to be additive: an ALTER on a table another card owns
            // is a merge conflict in the ladder, not a refactor.
            String sql = executableSql(read(V47));
            assertThat(sql).doesNotContainIgnoringCase("ALTER TABLE");
            assertThat(sql).doesNotContainIgnoringCase("DROP ");
        }

        @Test
        void v46IsAlreadyInMainSoTheLadderStaysContinuous() {
            // Flyway runs with outOfOrder=false. V47 may only sit on top of V46 because
            // V46 reached main first.
            assertThat(exists(V46)).as("V46 (225 MR2) must be in main").isTrue();
        }

        @Test
        void v47IsClaimedExactlyOnce() throws IOException {
            List<String> files;
            try (var paths = java.nio.file.Files.list(
                    java.nio.file.Paths.get("src/main/resources/db/migration"))) {
                files = paths.map(path -> path.getFileName().toString())
                        .filter(name -> name.endsWith(".sql"))
                        .toList();
            }
            assertThat(files).filteredOn(name -> name.startsWith("V47__")).hasSize(1);
        }
    }

    @Nested
    @DisplayName("The vocabularies, each CHECK on one line (MigrationSqlSyntaxTest)")
    class Constraints {

        @Test
        void threeNamedCheckConstraintsAreDeclared() {
            String sql = executableSql(read(V47));
            assertThat(Pattern.compile("CONSTRAINT\\s+\\w+\\s+CHECK").matcher(sql).results().count())
                    .as("direction in (start, stop), kind in (wol, command, webhook), "
                            + "status in (ok, failed, skipped_allowlist, skipped_duplicate)")
                    .isEqualTo(3);
        }

        @Test
        void everyCheckSitsOnItsOwnLine() {
            // MigrationSqlSyntaxTest reads a CREATE TABLE body line by line and accepts a
            // line only when it is a column or ONE named constraint. A CHECK split across
            // two lines is the same class of error V33 let through to dev.
            List<String> lines = read(V47).lines()
                    .map(String::trim)
                    .filter(line -> line.startsWith("CONSTRAINT") && line.contains("CHECK"))
                    .toList();
            assertThat(lines).hasSize(3);
            assertThat(lines).allMatch(line -> line.endsWith(",") || line.endsWith(")"));
        }

        @Test
        void theStoredDirectionIsTheDatabaseWordNotTheApiWord() {
            // resource_actions (V45) stores 'start'/'stop'; the API speaks 'on_start'/
            // 'on_stop' because that is the word due-actions publishes. The log stores the
            // database word so it joins to the declaration it answers without a second
            // translation, and the service is the only place that translates.
            assertThat(table())
                    .containsPattern("direction\\s+VARCHAR\\(8\\)\\s+NOT\\s+NULL")
                    .containsPattern("direction\\s+IN\\s*\\(\\s*'start'\\s*,\\s*'stop'\\s*\\)");
        }

        @Test
        void theKindVocabularyIsTheOneV45AllowsAndTheOneTheAdapterImplements() {
            // A report naming a kind that no adapter rule can perform is the row this
            // whole feature exists to prevent, so the two CHECKs must say one thing.
            assertThat(table())
                    .containsPattern("kind\\s+VARCHAR\\(16\\)\\s+NOT\\s+NULL")
                    .containsPattern("kind\\s+IN\\s*\\(\\s*'wol'\\s*,\\s*'command'\\s*,"
                            + "\\s*'webhook'\\s*\\)");
            List<String> declared = matching(statements(read(V45)),
                    "^\\s*CREATE TABLE\\s+resource_actions");
            assertThat(declared).hasSize(1);
            assertThat(declared.get(0))
                    .containsPattern("kind\\s+IN\\s*\\(\\s*'wol'\\s*,\\s*'command'\\s*,"
                            + "\\s*'webhook'\\s*\\)");
        }

        @Test
        void skippedAllowlistIsAStoredStatusBecauseRefusingIsADecisionNotAFailure() {
            // The four statuses are the whole point of the table: 'ok' and 'failed' would
            // be enough for a counter, but 'skipped_allowlist' is the security model
            // reporting that a host refused a command from the database, and
            // 'skipped_duplicate' is the dedup being visible. Neither can be folded into
            // 'failed' without losing the only fact the operator acts on.
            assertThat(table())
                    .containsPattern("status\\s+VARCHAR\\(24\\)\\s+NOT\\s+NULL")
                    .containsPattern("status\\s+IN\\s*\\(\\s*'ok'\\s*,\\s*'failed'\\s*,"
                            + "\\s*'skipped_allowlist'\\s*,\\s*'skipped_duplicate'\\s*\\)");
        }

        @Test
        void theEntityMirrorsEveryCheckBecauseTheTestSchemaComesFromTheEntities() {
            // Flyway is off on H2, so a CHECK that exists only in SQL is untestable here and
            // holds on dev alone. Each name therefore appears twice, and this test is what
            // keeps the two copies from drifting.
            assertThat(java.util.Arrays.stream(
                            ResourceActionResult.class
                                    .getAnnotationsByType(org.hibernate.annotations.Check.class))
                    .collect(java.util.stream.Collectors.toMap(
                            org.hibernate.annotations.Check::name,
                            org.hibernate.annotations.Check::constraints)))
                    .containsEntry("chk_resource_action_results_direction",
                            "direction IN ('start', 'stop')")
                    .containsEntry("chk_resource_action_results_kind",
                            "kind IN ('wol', 'command', 'webhook')")
                    .containsEntry("chk_resource_action_results_status",
                            "status IN ('ok', 'failed', 'skipped_allowlist', "
                                    + "'skipped_duplicate')");
        }
    }

    @Nested
    @DisplayName("No unique key on the boundary — a decision, pinned")
    class NoUniqueKey {

        @Test
        void oneBoundaryMayBeReportedTwiceOnPurpose() {
            // The adapter polls every five minutes and the due-actions window is ±2
            // minutes, so one boundary is legitimately seen twice: the first report says
            // what it did, the second says it skipped the duplicate. A UNIQUE
            // (resource_id, direction, boundary_at) would force the adapter to stop
            // writing that evidence, or make the second report a 409 — and a log that
            // cannot say "I saw this again and did nothing" is a log that cannot prove
            // its own deduplication.
            assertThat(table())
                    .doesNotContainIgnoringCase("UNIQUE")
                    .doesNotContainIgnoringCase("PRIMARY KEY (resource_id");
        }

        @Test
        void theBoundaryAndTheReceiptAreTwoDifferentColumns() {
            // boundary_at is the identity of the event (the `at` of the due-actions row);
            // created_at is when wiki received the sentence. Collapsing them would make a
            // late report look like a late boundary, which is the one thing an operator
            // needs to tell apart when a machine did not wake up.
            assertThat(table())
                    .containsPattern("boundary_at\\s+TIMESTAMP\\s+NOT\\s+NULL")
                    .containsPattern("created_at\\s+TIMESTAMP\\s+NOT\\s+NULL");
        }
    }

    @Nested
    @DisplayName("Column types, because the postgres profile runs with validate")
    class ColumnTypes {

        @Test
        void noTimestampWithTimeZoneAnywhere() {
            // SPEC rule 11b: TIMESTAMPTZ maps to java.time.Instant, which no entity here
            // uses; Hibernate's validate would then refuse the schema at startup.
            assertThat(executableSql(read(V47))).doesNotContain("TIMESTAMPTZ");
        }

        @Test
        void theTimeColumnsAreTimestampsAndTheEntityFieldsAreLocalDateTime()
                throws NoSuchFieldException {
            assertThat(LocalDateTime.class)
                    .isEqualTo(ResourceActionResult.class.getDeclaredField("boundaryAt")
                            .getType());
            assertThat(LocalDateTime.class)
                    .isEqualTo(ResourceActionResult.class.getDeclaredField("createdAt")
                            .getType());
        }

        @Test
        void detailIsBoundedAndTheAdapterIdIsBounded() {
            // detail is a sentence for an operator, not a payload: the adapter truncates to
            // the same 500 before posting, so the truncation is a decision made once rather
            // than a 400 the adapter has to discover at runtime.
            assertThat(table())
                    .containsPattern("detail\\s+VARCHAR\\(500\\)")
                    .containsPattern("adapter\\s+VARCHAR\\(64\\)");
        }

        @Test
        void detailAndAdapterAreNullableBecauseAReportNeedsOnlyTheVocabulary() {
            assertThat(table()).doesNotContainPattern("detail\\s+VARCHAR\\(500\\)\\s+NOT\\s+NULL");
            assertThat(table()).doesNotContainPattern("adapter\\s+VARCHAR\\(64\\)\\s+NOT\\s+NULL");
        }

        @Test
        void theActionHangsOffAResourceAndGoesAwayWithIt() {
            assertThat(table())
                    .containsPattern("resource_id\\s+BIGINT\\s+NOT\\s+NULL\\s+REFERENCES\\s+"
                            + "resources\\s*\\(\\s*id\\s*\\)\\s+ON\\s+DELETE\\s+CASCADE");
        }
    }

    @Nested
    @DisplayName("The index the read needs")
    class Indexes {

        @Test
        void v47CreatesExactlyOneIndex() {
            assertThat(matching(statements(read(V47)), "^\\s*CREATE INDEX")).hasSize(1);
        }

        @Test
        void theIndexLeadsWithTheResourceAndCarriesTheReceiptTime() {
            // "the newest reports of one resource" is the only read pattern this endpoint
            // supports, and it is the pattern the UI and the operator both use.
            List<String> indexes = matching(statements(read(V47)), "^\\s*CREATE INDEX");
            assertThat(indexes.get(0)).containsPattern(
                    "ON\\s+resource_action_results\\s*\\(\\s*resource_id\\s*,\\s*created_at\\s*\\)");
        }
    }

    @Nested
    @DisplayName("The neighbours are untouched")
    class NeighboursUntouched {

        @Test
        void v45StillCreatesTheThreeActionAndActorTables() {
            List<String> creates = matching(statements(read(V45)), "^\\s*CREATE TABLE");
            assertThat(creates).hasSize(3);
            assertThat(creates).anyMatch(s -> s.contains("resource_actions"));
        }

        @Test
        void v46StillSaysWhatItWasWrittenToSay() {
            // V47 reads V45's vocabulary but touches neither file. A rewritten version
            // fails the next start on .219 with a Flyway checksum mismatch — the ladder is
            // append-only.
            String sql = executableSql(read(V46));
            assertThat(sql).doesNotContain("resource_action_results");
            assertThat(matching(statements(read(V25)), "^\\s*CREATE TABLE")).hasSize(2);
        }

        @Test
        void v47DoesNotMentionAnyTableItDoesNotCreate() {
            String sql = executableSql(read(V47));
            assertThat(sql).doesNotContain("resource_availability");
            assertThat(sql).doesNotContain("actor_availability");
            assertThat(sql).doesNotContain("wake_deliveries");
        }
    }

    @Nested
    @DisplayName("The entity declares no column the migration does not have")
    class EntityColumns {

        @Test
        void everyPersistentFieldOfTheEntityHasAColumn() {
            String create = table();
            for (Field field : ResourceActionResult.class.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                String column = camelToSnake(field.getName());
                assertThat(create)
                        .as("%s.%s → column %s", ResourceActionResult.class.getSimpleName(),
                                field.getName(), column)
                        .contains(column + " ");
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
