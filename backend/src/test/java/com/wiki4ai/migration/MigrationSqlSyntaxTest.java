package com.wiki4ai.migration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Static syntax guard over the whole Flyway ladder.
 * <p>
 * The other tests in this package read one named migration and assert on its content.
 * This one asks a different question, and asks it of <em>every</em> file, because the
 * defect that reached dev on 2026-11-21 was not a wrong column or a wrong index — it was
 * SQL that <strong>does not parse at all</strong>. In {@code V33} a comment lost its
 * {@code -- } and the leftover text became a bare string literal in the middle of a
 * {@code CREATE TABLE} column list:
 * <p>
 * {@code ERROR: syntax error at or near "'mention,decision,blocker,handoff,lease_reaped'"}
 * <p>
 * Nothing in the pipeline could see that. Tests run on H2 with Flyway disabled — the
 * schema comes from the entities — so migration SQL is never executed in CI, and the file
 * is only ever executed when a real Postgres on dev applies it. By then it is a stopped
 * backend, not a failed build.
 * <p>
 * The guard is therefore lexical and deliberately narrow. It does not emulate Postgres
 * and does not claim to: it checks the shapes that a human review keeps finding and CI
 * keeps missing — a file Flyway cannot version, a statement whose parentheses do not
 * close, and a {@code CREATE TABLE} body holding a line that is neither a column nor a
 * constraint. A bare quoted line elsewhere (a value on its own line in a backfill
 * {@code SELECT}) is legal SQL, so the check is scoped to table bodies on purpose: a
 * guard that fires on valid SQL is a guard everyone learns to ignore.
 */
@DisplayName("Migration SQL: syntax guard across the whole ladder")
class MigrationSqlSyntaxTest {

    private static final Path DIR = Paths.get("src/main/resources/db/migration");

    /** Flyway's own naming contract: {@code V<version>__snake_case_description.sql}. */
    private static final Pattern NAME = Pattern.compile("^V\\d+__[a-z0-9_]+\\.sql$");

    /** Opens a column list: {@code CREATE TABLE [IF NOT EXISTS] name (}. */
    private static final Pattern CREATE_TABLE =
            Pattern.compile("^\\s*CREATE\\s+(TEMP|TEMPORARY|UNLOGGED)?\\s*TABLE\\s+(IF\\s+NOT\\s+EXISTS\\s+)?[\\w.\"]+\\s*\\($",
                    Pattern.CASE_INSENSITIVE);

    /** A line that may legally sit in a column list: a named column, or a table constraint. */
    private static final Pattern COLUMN_OR_CONSTRAINT =
            Pattern.compile("^(CONSTRAINT\\s+[\\w]+\\s+)?(CHECK|PRIMARY\\s+KEY|UNIQUE|FOREIGN\\s+KEY|EXCLUDE|LIKE)\\b"
                            + "|^[A-Za-z_][\\w\"]*\\s+\\S",
                    Pattern.CASE_INSENSITIVE);

    private static List<Path> migrations() throws IOException {
        assertThat(DIR).as("migration directory must be readable from the CWD").isDirectory();
        try (Stream<Path> stream = Files.list(DIR)) {
            return stream.filter(p -> p.getFileName().toString().endsWith(".sql"))
                    .sorted()
                    .toList();
        }
    }

    /**
     * Remove {@code --} comments, single-quoted literals and dollar-quoted bodies so the
     * checks cannot be fooled by text that is data rather than syntax. Dollar quoting
     * matters: migrations end in {@code plpgsql} bodies, and inside them a line may
     * legally begin with a quote or hold an unbalanced parenthesis.
     */
    private static String strip(String line, boolean[] insideDollarQuote) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (insideDollarQuote[0]) {
                if (c == '$' && line.startsWith("$$", i)) {
                    insideDollarQuote[0] = false;
                    i++;
                }
                continue;
            }
            if (c == '-' && line.startsWith("--", i)) {
                break;
            }
            if (c == '\'') {
                int close = line.indexOf('\'', i + 1);
                if (close < 0) {
                    // Unterminated literal on this line: keep the quote so the shape
                    // checks below see something is wrong rather than silently erasing it.
                    out.append('\'');
                    break;
                }
                out.append("''");
                i = close;
                continue;
            }
            if (c == '$' && line.startsWith("$$", i)) {
                insideDollarQuote[0] = true;
                i++;
                continue;
            }
            out.append(c);
        }
        return out.toString();
    }

    @Test
    void everyMigrationFileNameFollowsFlywaysContract() throws IOException {
        List<String> wrong = new ArrayList<>();
        for (Path file : migrations()) {
            String name = file.getFileName().toString();
            if (!NAME.matcher(name).matches()) {
                wrong.add(name);
            }
        }
        assertThat(wrong)
                .as("a file Flyway cannot version is a broken ladder, not a style detail")
                .isEmpty();
    }

    @Test
    void parenthesesBalanceInEveryMigration() throws IOException {
        List<String> unbalanced = new ArrayList<>();
        for (Path file : migrations()) {
            boolean[] dollarQuote = {false};
            int depth = 0;
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String code = strip(raw, dollarQuote);
                for (int i = 0; i < code.length() && depth >= 0; i++) {
                    char c = code.charAt(i);
                    if (c == '(') {
                        depth++;
                    } else if (c == ')') {
                        depth--;
                    }
                }
                if (depth < 0) {
                    break;
                }
            }
            if (depth != 0) {
                unbalanced.add(file.getFileName() + " (depth " + depth + ")");
            }
        }
        assertThat(unbalanced)
                .as("an unclosed parenthesis is a statement Postgres will reject at apply time")
                .isEmpty();
    }

    @Test
    void everyCreateTableBodyHoldsOnlyColumnsAndConstraints() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (Path file : migrations()) {
            boolean[] dollarQuote = {false};
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int depth = 0;
            boolean inTableBody = false;
            int tableOpenLine = 0;
            for (int i = 0; i < lines.size(); i++) {
                String raw = lines.get(i);
                String code = strip(raw, dollarQuote);
                if (code.isBlank()) {
                    continue;
                }
                if (!inTableBody && CREATE_TABLE.matcher(code).find()) {
                    inTableBody = true;
                    tableOpenLine = i + 1;
                    depth = 1;
                    continue;
                }
                if (!inTableBody) {
                    continue;
                }
                for (int c = 0; c < code.length(); c++) {
                    char ch = code.charAt(c);
                    if (ch == '(') {
                        depth++;
                    } else if (ch == ')') {
                        depth--;
                    }
                }
                if (depth <= 0) {
                    // The closing line may also carry trailing SQL; it is not a column.
                    inTableBody = false;
                    continue;
                }
                if (!COLUMN_OR_CONSTRAINT.matcher(code.trim()).find()) {
                    offenders.add(file.getFileName() + ":" + (i + 1)
                            + " (table body opened on line " + tableOpenLine + ")  "
                            + raw.trim());
                }
            }
        }
        assertThat(offenders)
                .as("every line of a CREATE TABLE body is a column or a constraint; a bare "
                        + "string there is a comment that lost its `-- ` — this is exactly how "
                        + "V33 stopped Postgres (2026-11-21, found on the dev DB, invisible to CI)")
                .isEmpty();
    }
}
