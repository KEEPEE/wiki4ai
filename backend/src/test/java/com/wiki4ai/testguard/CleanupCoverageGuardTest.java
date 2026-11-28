package com.wiki4ai.testguard;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * WI 105 follow-up — a class that writes into a shared table must clean that table in
 * the same class. Static, order-independent, no Spring context, no database.
 *
 * <p>Every {@code @SpringBootTest} here shares {@code jdbc:h2:mem:testdb} with
 * {@code create-drop}. Ids recycle; a row left behind by class A meets class B's unique
 * key ({@code natural_key} — WI 105 itself — or
 * {@code uq_work_item_comment_mentions (comment_id, actor_id)}) or B's inbox cursor
 * ({@code mention:<id>}) and turns an unrelated class red. WI 105 fixed one table by
 * hand; this guard makes the fix a rule.</p>
 *
 * <p>A write is: {@code INSERT INTO <t>}; a {@code post(...)} whose path names
 * {@code /changes} → {@code work_item_changes}, {@code /comments} →
 * {@code work_item_comments}, {@code /auth/refresh} → {@code refresh_tokens}; or an
 * {@code @handle} token → {@code work_item_comment_mentions}. The handoff's
 * {@code to_handle} is deliberately NOT mapped to mentions: it is validated and read
 * from the payload, and the one production write into that table is
 * {@code WorkItemMentionService.recordMentions}, triggered by an {@code @handle} in a
 * comment BODY (measured on main 2026-11-22: no handoff-posting class writes a mention
 * row). Scope: {@code @SpringBootTest} files without a private {@code jdbc:h2:mem:}
 * database; the {@code testguard} package is tooling, not a test. Cleanup accepted: any
 * {@code DELETE FROM <t>} in the same file — conservative on purpose: over-cleaning is
 * a no-op, under-cleaning is the bug.</p>
 *
 * <p>Not a vacuum: {@link #guardIsNotVacuous()} demands exactly four named violations
 * on a fixture that writes four tables and cleans none, and acceptance of the same
 * writes in a compliant fixture; {@link #guardActuallySeesTheRealSuite()} floors the
 * file and write counts.</p>
 */
class CleanupCoverageGuardTest {

    private static final Path TEST_SOURCE_ROOT = locate("src/test/java");
    private static final Path FIXTURE_ROOT = locate("src/test/resources/testguard-fixtures");

    private static final Map<String, String> POST_PATH_TO_TABLE = Map.of(
            "\"/changes", "work_item_changes",
            "\"/comments", "work_item_comments",
            "\"/auth/refresh", "refresh_tokens");
    private static final String MENTIONS_TABLE = "work_item_comment_mentions";

    private static final Pattern INSERT = Pattern.compile("INSERT\\s+INTO\\s+([a-z_][a-z0-9_]*)");
    private static final Pattern DELETE = Pattern.compile("DELETE\\s+FROM\\s+([a-z_][a-z0-9_]*)");
    private static final Pattern POST_CALL = Pattern.compile("post\\(");
    // "@" concatenation or a handle-shaped token; an e-mail domain has no hyphen and is
    // not handle-shaped, which is what keeps the heuristic quiet on fixture addresses.
    private static final Pattern MENTION_TOKEN = Pattern.compile("\"@\"|@[a-z][a-z0-9]*(?:-[a-z0-9]+)+");
    private static final Pattern PRIVATE_DB = Pattern.compile("jdbc:h2:mem:([A-Za-z0-9_]+)");

    record Violation(String file, int line, String testClass, String table, String evidence) {
        String describe() {
            return testClass + " (" + file + ":" + line + ") writes into " + table
                    + " [" + evidence + "] but the file has no DELETE FROM " + table;
        }
    }

    record Scan(int filesScanned, int mappedWrites, List<Violation> violations) {}

    @Test
    @DisplayName("no integration class writes a shared table it does not clean in the same file")
    void suiteHasNoWriteWithoutCleanup() throws IOException {
        Scan scan = scanTree(TEST_SOURCE_ROOT);
        if (!scan.violations().isEmpty()) {
            fail("CleanupCoverage regression (WI 105 follow-up): " + scan.violations().size()
                    + " of " + scan.mappedWrites + " mapped writes in " + scan.filesScanned()
                    + " shared-H2 classes have no matching DELETE FROM. A leftover row meets"
                    + " the next class's unique key or inbox cursor:\n\n"
                    + describe(scan.violations())
                    + "\n\nFix: add the DELETE FROM to that class's cleanState()/tearDown,"
                    + " children before parents (mentions → comments → changes → events →"
                    + " items). Do NOT delete the write.");
        }
    }

    @Test
    @DisplayName("the guard sees the real suite: floors on files and mapped writes")
    void guardActuallySeesTheRealSuite() throws IOException {
        Scan scan = scanTree(TEST_SOURCE_ROOT);
        if (scan.filesScanned() < 100) {
            fail("expected at least 100 in-scope @SpringBootTest sources, got " + scan.filesScanned()
                    + " — the scanner is looking at the wrong path");
        }
        if (scan.mappedWrites() < 30) {
            fail("expected at least 30 mapped writes across the suite, got " + scan.mappedWrites()
                    + " — a detector that sees no writes guards nothing");
        }
    }

    @Test
    @DisplayName("fixtures prove the detector flags and accepts, so zero findings is a proof")
    void guardIsNotVacuous() throws IOException {
        Scan missing = scanFile(FIXTURE_ROOT.resolve("CleanupMissingFixture.java"));
        if (missing.violations().size() != 4) {
            fail("expected exactly 4 violations in CleanupMissingFixture, got "
                    + missing.violations().size() + ":\n" + describe(missing.violations()));
        }
        Set<String> tables = missing.violations().stream()
                .map(Violation::table).collect(Collectors.toCollection(TreeSet::new));
        if (!tables.equals(Set.of("work_item_changes", "work_item_comment_mentions",
                "work_item_comments", "work_item_events"))) {
            fail("the fixture must be flagged on exactly these tables, got: " + tables);
        }
        for (Violation v : missing.violations()) {
            if (v.line() <= 0) {
                fail("violation without a line number: " + v.describe());
            }
        }

        Scan compliant = scanFile(FIXTURE_ROOT.resolve("CleanupCompliantFixture.java"));
        if (compliant.mappedWrites() < 4) {
            fail("the compliant fixture must show at least 4 mapped writes, saw "
                    + compliant.mappedWrites() + " — the detector misses the pattern it accepts");
        }
        if (!compliant.violations().isEmpty()) {
            fail("detector flagged the compliant fixture:\n" + describe(compliant.violations()));
        }
    }

    // ── scanning ──────────────────────────────────────────────────────────────

    private static Scan scanTree(Path root) throws IOException {
        List<Violation> violations = new java.util.ArrayList<>();
        int files = 0;
        int writes = 0;
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path p : stream.filter(f -> f.toString().endsWith(".java")).toList()) {
                if (p.startsWith(FIXTURE_ROOT)) {
                    continue;
                }
                Scan one = scanFile(p);
                files += one.filesScanned();
                writes += one.mappedWrites();
                violations.addAll(one.violations());
            }
        }
        return new Scan(files, writes, violations);
    }

    /** A file outside the scope (not @SpringBootTest, private db, testguard tooling) scans as empty. */
    private static Scan scanFile(Path file) throws IOException {
        String name = file.getFileName().toString();
        if (!name.endsWith(".java")) {
            return new Scan(0, 0, List.of());
        }
        String text = Files.readString(file);
        if (!text.contains("@SpringBootTest") || fileContainsPrivateDb(text) || isTooling(file)) {
            return new Scan(0, 0, List.of());
        }
        Set<String> cleaned = new TreeSet<>();
        DELETE.matcher(text).results().forEach(m -> cleaned.add(m.group(1)));

        List<Violation> violations = new java.util.ArrayList<>();
        Set<String> writes = new TreeSet<>();
        Matcher ins = INSERT.matcher(text);
        while (ins.find()) {
            writes.add(ins.group(1));
            if (!cleaned.contains(ins.group(1))) {
                violations.add(new Violation(name, lineOf(text, ins.start()), classOf(name),
                        ins.group(1), "INSERT INTO"));
            }
        }
        Matcher post = POST_CALL.matcher(text);
        while (post.find()) {
            String window = text.substring(post.start(),
                    Math.min(text.length(), post.start() + 400)).split(";", 2)[0];
            for (Map.Entry<String, String> e : POST_PATH_TO_TABLE.entrySet()) {
                if (window.contains(e.getKey())) {
                    writes.add(e.getValue());
                    if (!cleaned.contains(e.getValue())) {
                        violations.add(new Violation(name, lineOf(text, post.start()), classOf(name),
                                e.getValue(), "POST " + e.getKey()));
                    }
                }
            }
        }
        Matcher mention = MENTION_TOKEN.matcher(text);
        if (mention.find()) {
            writes.add(MENTIONS_TABLE);
            if (!cleaned.contains(MENTIONS_TABLE)) {
                violations.add(new Violation(name, lineOf(text, mention.start()), classOf(name),
                        MENTIONS_TABLE, "@handle in a comment body"));
            }
        }
        return new Scan(1, writes.size(), violations);
    }

    private static boolean fileContainsPrivateDb(String text) {
        Matcher m = PRIVATE_DB.matcher(text);
        while (m.find()) {
            if (!"testdb".equals(m.group(1))) {
                return true;
            }
        }
        return false;
    }

    /** The guard's own package is tooling, not an integration test. */
    private static boolean isTooling(Path file) {
        for (Path p = file.getParent(); p != null && p.getNameCount() > 0; p = p.getParent()) {
            if ("testguard".equals(p.getFileName().toString())) {
                return true;
            }
        }
        return false;
    }

    private static int lineOf(String text, int index) {
        return 1 + (int) text.substring(0, index).chars().filter(c -> c == '\n').count();
    }

    private static String classOf(String fileName) {
        return fileName.substring(0, fileName.length() - ".java".length());
    }

    private static String describe(List<Violation> violations) {
        return violations.stream().map(Violation::describe).collect(Collectors.joining("\n"));
    }

    /** Same resolution rule as SharedTableStateGuardTest: module cwd, code-source fallback. */
    private static Path locate(String relative) {
        Path cwd = Paths.get("").toAbsolutePath();
        if (Files.isDirectory(cwd.resolve(relative))) {
            return cwd.resolve(relative);
        }
        try {
            Path here = Paths.get(CleanupCoverageGuardTest.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            for (Path p = here; p != null; p = p.getParent()) {
                if (Files.isDirectory(p.resolve(relative))) {
                    return p.resolve(relative);
                }
            }
        } catch (Exception whereAmI) {
            // fall through
        }
        throw new IllegalStateException("cannot locate " + relative);
    }
}
