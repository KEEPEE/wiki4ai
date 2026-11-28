package com.wiki4ai.testguard;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-144 (AC of WIKI4AI-266) — CI guard: a new direct {@code Role.ADMIN} check
 * outside the allowlist fails the build.
 *
 * <h2>Why this test exists</h2>
 * WIKI4AI-141 moved 24 authorization branches off the bare {@code user.getRole() ==
 * Role.ADMIN} test and onto {@link com.wiki4ai.service.EffectiveAdmin} —
 * {@code mayActAsAdmin(user)} / {@code credentialMayCarryAdmin()} — so that an agent
 * token can no longer carry the owner's ADMIN role. The acceptance criterion of
 * WIKI4AI-266 has a second half the migration alone cannot deliver: nothing today
 * stops the <em>next</em> author from writing {@code if (user.getRole() == Role.ADMIN)}
 * again in a new service and silently reintroducing the hole. This test is that stop.
 *
 * <h2>Per-file count pinning (WIKI4AI-146, follow-up of the !162 review)</h2>
 * The original allowlist was a {@code Set<String>} — file-level. A new
 * {@code Role.ADMIN} branch added <em>inside an already-allowlisted file</em>
 * (DocumentService, AuthService, …) would have passed without anyone noticing. The
 * allowlist is therefore now a {@code Map<String, Integer>} pinning the exact number
 * of regex occurrences per file, and the comparison is whole-map in both directions:
 * a file in the scan but not in the map fails, a file in the map whose count differs
 * fails (an <em>increase or a decrease</em> — the map pins the exact count, it is not
 * a maximum), and a map entry whose file no longer mentions {@code Role.ADMIN} at all
 * fails too. Every new (or removed) use of {@code Role.ADMIN} now requires a
 * deliberate, reviewed change of this map.
 *
 * <h2>Why a source scanner and not ArchUnit</h2>
 * ArchUnit is not a dependency of this module and the card forbids adding one. The
 * rule is also not expressible as a bytecode class-dependency rule anyway: a call to
 * {@code user.getRole()} appears in bytecode whether the comparison that follows is
 * {@code == Role.ADMIN} (forbidden) or the {@code EffectiveAdmin} verdict (required),
 * and the enum constant itself is inlined as an ordinal reference, not a readable
 * token. The rule lives in source text, so the guard reads source text — same
 * static-analysis reasoning as {@link SurefireIncludeGuardTest} and
 * {@link SharedTableStateGuardTest}: no database, no Spring context, no ordering,
 * one deterministic walk of {@code src/main/java}.
 *
 * <h2>Scope of the scan</h2>
 * Only {@code src/main/java} is scanned — test sources legitimately build ADMIN
 * fixtures and would drown the rule. The pattern is word-boundary
 * {@code Role.ADMIN}, so it also catches a fully-qualified
 * {@code com.wiki4ai.model.Role.ADMIN} and a hypothetical
 * {@code import static com.wiki4ai.model.Role.ADMIN;} (the import statement itself
 * contains the token, so the file is flagged even if every later use says bare
 * {@code ADMIN}). The scan is raw text: a mention inside a comment or javadoc counts
 * too — deliberately, because a commented-out {@code Role.ADMIN} branch is one
 * uncomment away from being live, and the allowlist below is short enough that
 * javadoc mentions in {@code EffectiveAdmin} cost nothing. The enum declaration in
 * {@code model/Role.java} ({@code ADMIN,}) does not match the pattern and needs no
 * entry.
 *
 * <h2>Why an empty scan is not accepted as success</h2>
 * A guard reading the wrong directory passes vacuously — the exact failure mode
 * WIKI4AI-202 documented. Two regression tests close it: one scans a synthetic file
 * written into a {@link TempDir} (the scanner is not a no-op, independent of the
 * checkout), the other asserts the real scan finds {@code Role.ADMIN} in the rule
 * definition itself ({@code EffectiveAdmin.java} — the one file that can never
 * legitimately stop containing it while the rule exists). The count-mismatch tests
 * below additionally prove the comparison logic itself fires on a {@code @TempDir}
 * tree, independent of the checkout.
 *
 * <h2>Behaviour when sources are absent</h2>
 * The module root is located from the working directory first, then by walking up
 * from the code-source location ({@code target/test-classes} → module root), so the
 * guard runs no matter where Maven is invoked. If a CI environment copied only
 * compiled classes and no sources, the guard tests abort as <em>skipped</em> with an
 * explicit message instead of passing on an empty list — a skip is visible in the
 * surefire report, a vacuous pass is not. In this repository's CI
 * ({@code .gitlab-ci.yml} runs {@code mvn -q test} on a full checkout) the sources
 * are present and the guard runs.
 */
class RoleAdminAllowlistGuardTest {

    /**
     * Direct use of the enum constant: {@code Role.ADMIN}, with or without whitespace
     * around the dot, word-bounded so {@code Role.ADMIN_FOO} or {@code XRole.ADMIN}
     * cannot sneak a different token through (and vice versa).
     */
    private static final Pattern DIRECT_ROLE_ADMIN = Pattern.compile("\\bRole\\s*\\.\\s*ADMIN\\b");

    /**
     * Files under {@code src/main/java} allowed to mention {@code Role.ADMIN}, pinned
     * to the exact per-file occurrence count of {@link #DIRECT_ROLE_ADMIN}
     * (WIKI4AI-146). The map is compared whole and in both directions — see the
     * count-pinning section of the class javadoc. Every entry is a deliberate,
     * reviewed exception — paths relative to the scanned root, so a new file that
     * merely shares a name with one of these is NOT allowed. When you change an
     * entry (add a file, or change its count) you must justify it in the commit AND
     * keep the comment here truthful.
     */
    private static final Map<String, Integer> ALLOWLIST = Map.ofEntries(
            // The rule itself. mayActAsAdmin()/check() compare the role and then gate
            // it with credentialMayCarryAdmin(); this is the ONLY place a direct
            // comparison is the definition of the rule rather than a use of it.
            // Count 4: two direct comparisons in the rule (lines 108, 195) plus two
            // javadoc mentions (lines 48, 181) — the raw scan counts javadoc too.
            Map.entry("com/wiki4ai/service/EffectiveAdmin.java", 4),

            // Bootstrap of the very first ADMIN account from ADMIN_INITIAL_* env vars:
            // line 87 `.role(Role.ADMIN)` is a data statement (User.builder()), not an
            // authorization branch. Count 1: that one data statement.
            Map.entry("com/wiki4ai/config/InitialAdminBootstrap.java", 1),

            // First-run setup flow (WIKI4AI-197): the first registered account becomes
            // ADMIN — line 209 `.role(Role.ADMIN)` is again a data statement at user
            // creation, not a permission check. Count 1: that one data statement.
            Map.entry("com/wiki4ai/service/AuthService.java", 1),

            // verifyAdminRole(): the role check at line 173 is immediately followed by
            // effectiveAdmin.requireCredentialMayCarryAdmin() — the WI-197 (REV-2 P0
            // #5) / WI-141 pattern: role necessary, credential decisive.
            // Count 1: that one role check.
            Map.entry("com/wiki4ai/service/AdminService.java", 1),

            // verifyAdminRole(username): same pattern — role check at line 111, then
            // requireCredentialMayCarryAdmin() at line 116 (export/import move the
            // whole instance's content). Count 1: that one role check.
            Map.entry("com/wiki4ai/service/MigrationService.java", 1),

            // verifyAdminRole(): same pattern — role check at line 149, then
            // requireCredentialMayCarryAdmin() at line 152. Count 1: that one role check.
            Map.entry("com/wiki4ai/service/EmbeddingService.java", 1),

            // verifyAdminRole(): same pattern, migrated by WI-141 itself (its javadoc
            // says "same pattern as AdminService/EmbeddingService/MigrationService") —
            // role check at line 91, then requireCredentialMayCarryAdmin() at line 94.
            // Count 1: that one role check.
            Map.entry("com/wiki4ai/service/IntegrityService.java", 1),

            // canSeePrivate(): the owner-or-ADMIN *visibility* predicate (private
            // documents/projects; a "no" is a 404 so existence is not revealed). Line
            // 126 combines the role with the credential inline:
            // `userRole == Role.ADMIN && effectiveAdmin.credentialMayCarryAdmin()` —
            // rewritten by WI-141 exactly so the ADMIN branch cannot be carried by an
            // agent token. It is a data-visibility rule guarded by the credential
            // gate, not an admin-privilege gate. Count 1: that one visibility predicate.
            Map.entry("com/wiki4ai/service/DocumentService.java", 1));

    /** The one file whose name is also the rule — used by the non-vacuity regression. */
    private static final String RULE_DEFINITION = "com/wiki4ai/service/EffectiveAdmin.java";

    @Test
    @DisplayName("no direct Role.ADMIN in src/main/java outside the reviewed allowlist, at the pinned per-file count")
    void directRoleAdminOutsideAllowlistFailsTheBuild() throws IOException {
        Path sourceRoot = locateMainSources();
        Assumptions.assumeTrue(sourceRoot != null,
                "src/main/java not found from the working directory nor from the code-source "
                        + "location — the guard cannot see the sources in this environment, "
                        + "so it is skipped rather than passing on an empty scan. "
                        + "In CI (full checkout, `mvn -q test`) this must never skip.");

        Map<String, Integer> found = scanForDirectRoleAdmin(sourceRoot);
        List<String> violations = allowlistViolations(found, ALLOWLIST);

        if (!violations.isEmpty()) {
            StringBuilder message = new StringBuilder("\n");
            for (String violation : violations) {
                message.append(violation).append('\n');
            }
            message.append('\n')
                    .append("Every file under src/main/java that mentions Role.ADMIN today (file: count):\n");
            for (Map.Entry<String, Integer> hit : found.entrySet()) {
                Integer expected = ALLOWLIST.get(hit.getKey());
                message.append("  ").append(hit.getKey()).append(": ").append(hit.getValue());
                message.append(expected == null ? "  [NOT ALLOWED]"
                        : expected.equals(hit.getValue()) ? "  [allowlisted, count matches]"
                        : "  [allowlisted, expected " + expected + "]");
                message.append('\n');
            }
            message.append('\n')
                    .append("Allowlist (file: expected count; each entry needs a reviewed justification comment):\n");
            ALLOWLIST.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> message.append("  ").append(entry.getKey())
                            .append(": ").append(entry.getValue()).append('\n'));
            message.append('\n')
                    .append("The scan is raw text: a mention in a comment or javadoc counts too. ")
                    .append("If your file only documents the rule, move the wording to a wiki doc ")
                    .append("or ask the director to extend the allowlist — do not just add a line here.")
                    .append('\n');
            throw new AssertionError(message.toString());
        }

        // The scan matches the allowlist exactly: same files, same per-file counts (WI 146).
        // Map.equals compares entries regardless of iteration order.
        assertThat(found).isEqualTo(ALLOWLIST);
    }

    @Test
    @DisplayName("regression: the scanner is not a no-op — it flags a synthetic Role.ADMIN file")
    void scannerDetectsSyntheticViolation(@TempDir Path tempDir) throws IOException {
        Path offender = tempDir.resolve("SomeNewService.java");
        Files.writeString(offender, """
                package com.wiki4ai.service;
                public class SomeNewService {
                    void gate(com.wiki4ai.model.User user) {
                        if (user.getRole() == Role.ADMIN) { }
                    }
                }
                """, StandardCharsets.UTF_8);
        Path innocent = tempDir.resolve("Clean.java");
        Files.writeString(innocent, """
                package com.wiki4ai.service;
                public class Clean {
                    boolean ok(com.wiki4ai.service.EffectiveAdmin ea, com.wiki4ai.model.User u) {
                        return ea.mayActAsAdmin(u);
                    }
                }
                """, StandardCharsets.UTF_8);

        Map<String, Integer> hits = scanForDirectRoleAdmin(tempDir);
        assertThat(hits.keySet()).containsExactly("SomeNewService.java");
        assertThat(hits).containsEntry("SomeNewService.java", 1);
    }

    @Test
    @DisplayName("regression: the real scan finds Role.ADMIN in the rule definition itself")
    void scanSeesTheRuleDefinition() throws IOException {
        Path sourceRoot = locateMainSources();
        Assumptions.assumeTrue(sourceRoot != null,
                "src/main/java not found — see directRoleAdminOutsideAllowlistFailsTheBuild().");

        Map<String, Integer> found = scanForDirectRoleAdmin(sourceRoot);
        assertThat(found.keySet())
                .as("the scan of %s must at least see the EffectiveAdmin rule itself; an empty "
                        + "or wrong-root scan would make the guard vacuous (WIKI4AI-202 lesson)",
                        sourceRoot)
                .isNotEmpty()
                .contains(RULE_DEFINITION);
    }

    @Test
    @DisplayName("count guard (WI 146): an extra Role.ADMIN in an allowlisted file fails on the count")
    void countGuardFailsOnExtraOccurrenceInAllowlistedFile(@TempDir Path tempDir) throws IOException {
        // Imitovaná štruktúra: allowlistovaný súbor (reálna rel. cesta z ALLOWLIST)
        // s o jeden výskyt viac, než pinuje allowlist — presne prípad z review !162
        // (nová Role.ADMIN vetva v už povolenom súbore).
        Path offender = tempDir.resolve(RULE_DEFINITION);
        Files.createDirectories(offender.getParent());
        Files.writeString(offender, """
                package com.wiki4ai.service;
                public class EffectiveAdmin {
                    boolean a(com.wiki4ai.model.User u) { return u.getRole() == Role.ADMIN; }
                    boolean b(com.wiki4ai.model.User u) { return u.getRole() == Role.ADMIN; }
                    boolean c(com.wiki4ai.model.User u) { return u.getRole() == Role.ADMIN; }
                    boolean d(com.wiki4ai.model.User u) { return u.getRole() == Role.ADMIN; }
                    boolean e(com.wiki4ai.model.User u) { return u.getRole() == Role.ADMIN; }
                }
                """, StandardCharsets.UTF_8);

        Map<String, Integer> found = scanForDirectRoleAdmin(tempDir);
        assertThat(found).isEqualTo(Map.of(RULE_DEFINITION, 5));

        List<String> violations = allowlistViolations(found, Map.of(RULE_DEFINITION, 4));
        assertThat(violations).hasSize(1);
        assertThat(violations.get(0))
                .contains(RULE_DEFINITION)
                .contains("nájdené 5 vs. očakávané 4")
                .contains("EffectiveAdmin.mayActAsAdmin()")
                .contains("vedome uprav");
    }

    @Test
    @DisplayName("count guard (WI 146): a reduced occurrence count is also a change — the guard fails too")
    void countGuardFailsOnReducedOccurrenceCount(@TempDir Path tempDir) throws IOException {
        // Zníženie počtu je tiež zmena — allowlist pinuje presný počet, nie maximum.
        Path shrunk = tempDir.resolve("com/wiki4ai/service/AdminService.java");
        Files.createDirectories(shrunk.getParent());
        Files.writeString(shrunk, """
                package com.wiki4ai.service;
                public class AdminService {
                    void verifyAdminRole(com.wiki4ai.model.User currentUser) {
                        if (currentUser.getRole() != Role.ADMIN) { }
                    }
                }
                """, StandardCharsets.UTF_8);

        Map<String, Integer> found = scanForDirectRoleAdmin(tempDir);
        List<String> violations = allowlistViolations(found, Map.of("com/wiki4ai/service/AdminService.java", 2));
        assertThat(violations).hasSize(1);
        assertThat(violations.get(0))
                .contains("com/wiki4ai/service/AdminService.java")
                .contains("nájdené 1 vs. očakávané 2");
    }

    @Test
    @DisplayName("count guard (WI 146): an allowlisted file that no longer mentions Role.ADMIN fails too (exact pinning)")
    void countGuardFailsOnAllowlistedFileMissingFromScan(@TempDir Path tempDir) throws IOException {
        // Celá mapa sa porovnáva obojsmerne: entry v allowliste, ktorého súbor už
        // Role.ADMIN neobsahuje, je tiež vedomá zmena — nesmie prejsť mlčky.
        Path innocent = tempDir.resolve("com/wiki4ai/service/AdminService.java");
        Files.createDirectories(innocent.getParent());
        Files.writeString(innocent, """
                package com.wiki4ai.service;
                public class AdminService {
                    void verifyAdminRole(com.wiki4ai.service.EffectiveAdmin ea, com.wiki4ai.model.User u) {
                        ea.requireMayActAsAdmin(u);
                    }
                }
                """, StandardCharsets.UTF_8);

        Map<String, Integer> found = scanForDirectRoleAdmin(tempDir);
        assertThat(found).isEmpty();

        List<String> violations = allowlistViolations(found, Map.of("com/wiki4ai/service/AdminService.java", 1));
        assertThat(violations).hasSize(1);
        assertThat(violations.get(0))
                .contains("com/wiki4ai/service/AdminService.java")
                .contains("očakáva 1");
    }

    /**
     * Compares the per-file occurrence counts from the scan against the allowlist and
     * returns human-readable violation messages (empty list = the scan matches the
     * allowlist exactly). Three failure shapes, WIKI4AI-146:
     * <ol>
     * <li>a scanned file that is not in the allowlist at all — the original WI-144
     * violation;</li>
     * <li>a scanned file that IS allowlisted but whose count differs from the pinned
     * one (increase <em>or</em> decrease — the map pins the exact count);</li>
     * <li>an allowlist entry whose file no longer appears in the scan at all — the
     * map is compared whole, in both directions.</li>
     * </ol>
     * Extracted from the real-source test so the comparison logic itself can be
     * exercised on a {@code @TempDir} tree, independent of the checkout.
     */
    private static List<String> allowlistViolations(Map<String, Integer> found, Map<String, Integer> allowlist) {
        List<String> violations = new ArrayList<>();
        for (Map.Entry<String, Integer> hit : found.entrySet()) {
            String file = hit.getKey();
            int seen = hit.getValue();
            Integer expected = allowlist.get(file);
            if (expected == null) {
                violations.add("Priamy Role.ADMIN mimo allowlistu v " + file
                        + ": použite EffectiveAdmin.mayActAsAdmin()/credentialMayCarryAdmin()"
                        + " (WI 141 / WIKI4AI-266).");
            } else if (!expected.equals(seen)) {
                violations.add("Neočakávaný počet výskytov Role.ADMIN v " + file
                        + ": nájdené " + seen + " vs. očakávané " + expected + "."
                        + " Nové autorizačné rozhodnutie patrí na"
                        + " EffectiveAdmin.mayActAsAdmin()/credentialMayCarryAdmin()"
                        + " (WI 141 / WIKI4AI-266); ak ide o zdokumentovaný dátový"
                        + " výskyt, vedome uprav očakávaný počet v allowliste (WI 146)."
                        + " Zníženie počtu je tiež zmena — allowlist pinuje presný počet,"
                        + " nie maximum.");
            }
        }
        for (Map.Entry<String, Integer> entry : new TreeMap<>(allowlist).entrySet()) {
            if (!found.containsKey(entry.getKey())) {
                violations.add("Allowlistovaný súbor " + entry.getKey()
                        + " už v skene neobsahuje žiadny výskyt Role.ADMIN (allowlist očakáva "
                        + entry.getValue() + ") — allowlist je presné pinovanie, vedome ho"
                        + " uprav alebo odstráň (WI 146).");
            }
        }
        return violations;
    }

    /**
     * Occurrence counts of {@link #DIRECT_ROLE_ADMIN} per {@code .java} file under
     * {@code root}, as a sorted map of paths relative to {@code root} to counts
     * ({@code >= 1}; files without a match are absent). One walk, one read per file —
     * deterministic and fast enough to run in every {@code mvn test}.
     */
    private static Map<String, Integer> scanForDirectRoleAdmin(Path root) throws IOException {
        Map<String, Integer> counts = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> javaFiles = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .sorted()
                    .toList();
            for (Path file : javaFiles) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                Matcher matcher = DIRECT_ROLE_ADMIN.matcher(text);
                int occurrences = 0;
                while (matcher.find()) {
                    occurrences++;
                }
                if (occurrences > 0) {
                    counts.put(root.relativize(file).toString().replace('\\', '/'), occurrences);
                }
            }
        }
        return counts;
    }

    /**
     * Locates {@code src/main/java}: the working directory first (Maven runs the
     * module build with the module directory as CWD), then walking up from this
     * class's code source ({@code .../backend/target/test-classes/...}) so the guard
     * also works when CI launches Maven from elsewhere. Returns null when neither
     * finds it — the caller reports that as a skip, never as a pass.
     */
    private static Path locateMainSources() {
        return locateOrNull("src/main/java", Files::isDirectory);
    }

    private static Path locateOrNull(String relative, Predicate<Path> exists) {
        Path cwd = Paths.get("").toAbsolutePath();
        if (exists.test(cwd.resolve(relative))) {
            return cwd.resolve(relative);
        }
        try {
            Path here = Paths.get(RoleAdminAllowlistGuardTest.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            for (Path p = here; p != null; p = p.getParent()) {
                if (exists.test(p.resolve(relative))) {
                    return p.resolve(relative);
                }
            }
        } catch (Exception whereAmI) {
            // fall through — the caller turns null into a loud skip message
        }
        return null;
    }
}
