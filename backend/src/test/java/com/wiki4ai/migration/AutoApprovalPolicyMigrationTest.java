package com.wiki4ai.migration;

import com.wiki4ai.model.ProjectEscalationPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V49 — {@code project_escalation_policy.auto_approval_policy} (WIKI4AI-238 zvysek,
 * automaticke rozhodovanie o approval requestoch).
 *
 * <p>Like every migration test here, it runs on H2 with Flyway disabled, so the SQL
 * of V49 is never executed locally — it is first executed on dev, where the postgres
 * profile runs {@code ddl-auto: validate} and a type mismatch stops the backend at
 * startup. Reading the file is the only place its text is checked before deployment.
 *
 * <h2>The allocation</h2>
 * V49 was reserved on work item 6 (comment 1125) before the first commit carrying it
 * (D-104, D-105). Below it, as the ladder actually landed: V47 = 251 E
 * resource_action_results (M2, in main via 07b7567) and V48 = 238 escalation (M1,
 * reserved as V47 on comment 1117, renumbered to V48 per D-105 after M2 took V47,
 * merged as !129). Flyway runs with {@code outOfOrder=false}, so this branch reaches
 * main only after both — the ladder lands in order, never renumbered after merge.
 *
 * <h2>Additive, and checked to be additive</h2>
 * V49 is one {@code ALTER TABLE ... ADD COLUMN}, nullable, no default, no backfill.
 * It alters nothing else, and the neighbours still say what they were written to say.
 */
@DisplayName("V49: project_escalation_policy.auto_approval_policy, additive")
class AutoApprovalPolicyMigrationTest {

    private static final String V49 =
            "db/migration/V49__add_project_auto_approval_policy.sql";
    private static final String V31 =
            "db/migration/V31__project_roles_and_escalation.sql";
    private static final String V48 =
            "db/migration/V48__approval_escalation_minutes.sql";

    private static String read(String resource) {
        try (InputStream stream = AutoApprovalPolicyMigrationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertThat(stream).as("%s must be on the classpath", resource).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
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

    @Nested
    @DisplayName("The file itself")
    class FileShape {

        @Test
        void v49IsClaimedExactlyOnce() throws IOException {
            List<String> files;
            try (var paths = java.nio.file.Files.list(
                    java.nio.file.Paths.get("src/main/resources/db/migration"))) {
                files = paths.map(path -> path.getFileName().toString())
                        .filter(name -> name.endsWith(".sql"))
                        .toList();
            }
            assertThat(files).filteredOn(name -> name.startsWith("V49__")).hasSize(1);
        }

        @Test
        void theOnlyStatementIsOneNullableAddColumn() {
            List<String> statements = statements(read(V49));
            assertThat(statements).hasSize(1);
            String alter = statements.get(0);
            assertThat(alter)
                    .matches("(?i)^ALTER TABLE project_escalation_policy "
                            + "ADD COLUMN auto_approval_policy VARCHAR\\(255\\)$");
        }

        @Test
        void nothingIsDroppedRenamedOrBackfilled() {
            String sql = executableSql(read(V49)).toUpperCase();
            assertThat(sql).doesNotContain("DROP");
            assertThat(sql).doesNotContain("RENAME");
            assertThat(sql).doesNotContain("UPDATE ");
            assertThat(sql).doesNotContain("NOT NULL");
            assertThat(sql).doesNotContain("DEFAULT");
        }
    }

    @Nested
    @DisplayName("The neighbours are untouched")
    class Neighbours {

        @Test
        void v31StillDescribesTheTableAsItWasWritten() {
            // The table V49 widens was created by V31; a rewritten V31 would change
            // the checksum and stop the next start on dev. V31 must not mention the
            // column V49 adds — the column exists only from V49 on.
            String v31 = read(V31);
            assertThat(v31).doesNotContain("auto_approval_policy");
        }
    }

    @Nested
    @DisplayName("The entity declares no column the migration does not have")
    class EntityColumns {

        @Test
        @DisplayName("každé perzistentné pole ProjectEscalationPolicy má stĺpec (V31 + V48 + V49)")
        void everyPersistentFieldHasAColumn() {
            // V31 created the table, V48 (M1, !129) added approval_escalation_minutes,
            // V49 (this card) adds auto_approval_policy. The mirror reads all three so
            // the entity can never declare a column no migration created.
            String columns = read(V31) + "\n" + read(V48) + "\n" + read(V49);
            for (Field field : ProjectEscalationPolicy.class.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                String column = camelToSnake(field.getName());
                assertThat(columns)
                        .as("ProjectEscalationPolicy.%s → column %s", field.getName(), column)
                        .containsPattern(Pattern.compile("\\b" + column + "\\b"));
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
