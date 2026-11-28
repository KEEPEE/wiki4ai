package com.wiki4ai.migration;

import com.wiki4ai.model.ProjectActor;
import com.wiki4ai.model.ProjectEscalationPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-228 (D-97): the contract between V31 and the Java it must agree with.
 * <p>
 * The test profile runs on H2 with Flyway disabled — Hibernate generates the schema
 * from the entities, so the CHECK constraint and the partial unique index of V31
 * never exist in a test run. Two consequences, and this file answers both:
 * <ol>
 *   <li>the list of aliases lives in <b>two</b> places (the SQL CHECK and
 *       {@code ProjectActor.ALIASES}); a test that reads the file is what keeps them
 *       from drifting, exactly like the two sources of truth for comment kinds;</li>
 *   <li>the invariants the DB would enforce have to be enforced by the service, and
 *       the shape of the DDL is what tells the service what to enforce.</li>
 * </ol>
 */
@DisplayName("V31: aliasy rolí a eskalačná politika (WIKI4AI-228)")
class ProjectRoleAliasMigrationTest {

    private static final String V31 = "db/migration/V31__project_roles_and_escalation.sql";

    private static String read(String resource) {
        try (InputStream stream = ProjectRoleAliasMigrationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertThat(stream).as("%s must be on the classpath", resource).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("could not read " + resource, e);
        }
    }

    /** The file with comments removed, so a name in prose cannot satisfy an assertion. */
    private static String executableSql(String sql) {
        return sql.replaceAll("(?m)--[^\\n]*", "").replaceAll("(?s)/\\*.*?\\*/", "");
    }

    private static String oneLine(String sql) {
        return executableSql(sql).replaceAll("\\s+", " ");
    }

    /** Surefire runs with the module directory as CWD; verified before it is trusted. */
    private static List<String> migrationFiles() {
        Path dir = Paths.get("src/main/resources/db/migration");
        // ClassLoader cannot list a classpath directory — that is why the other
        // migration tests probe single names. Here the whole ladder matters, so the
        // directory is read from disk, and the path is asserted first: a wrong CWD
        // would otherwise make the assertion pass on an empty list.
        assertThat(dir).as("migration directory must be readable from the CWD").isDirectory();
        List<String> files = new java.util.ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.map(p -> p.getFileName().toString())
                    .filter(n -> n.matches("V\\d+__.+\\.sql"))
                    .forEach(files::add);
        } catch (IOException e) {
            throw new AssertionError("could not list " + dir, e);
        }
        // V40 (WIKI4AI-236) is the first Java-based Flyway migration: a cycle-safe
        // label translation is not expressible as portable SQL (V34 itself refused
        // recursive closures), and D-106 runs migrations on real Postgres while
        // tests build the schema from entities on H2. A .java migration carries a
        // version too, so the ladder — one contract across both kinds — must see
        // it here. This widens the guard's reach; it never weakens an assertion.
        Path javaDir = Paths.get("src/main/java/db/migration");
        assertThat(javaDir).as("Java migration directory must be readable from the CWD")
                .isDirectory();
        try (Stream<Path> stream = Files.list(javaDir)) {
            stream.map(p -> p.getFileName().toString())
                    .filter(n -> n.matches("V\\d+__.+\\.java"))
                    .forEach(files::add);
        } catch (IOException e) {
            throw new AssertionError("could not list " + javaDir, e);
        }
        return files.stream().sorted().toList();
    }

    @Nested
    @DisplayName("alias na project_actors")
    class AliasColumn {

        @Test
        @DisplayName("zoznam aliasov v SQL CHECK je presne zoznam v Jave")
        void sqlCheckMatchesJavaConstants() {
            String sql = oneLine(read(V31));
            Matcher matcher = Pattern.compile(
                    "ck_project_actors_role_alias CHECK \\(role_alias IS NULL OR role_alias IN \\(([^)]*)\\)\\)")
                    .matcher(sql);
            assertThat(matcher.find()).as("the alias CHECK must exist in V31").isTrue();

            Set<String> fromSql = new LinkedHashSet<>();
            for (String token : matcher.group(1).split(",")) {
                fromSql.add(token.trim().replace("'", ""));
            }

            assertThat(fromSql)
                    .as("SQL CHECK and ProjectActor.ALIASES are two sources of truth "
                            + "for the same vocabulary; they must be the same set")
                    .containsExactlyInAnyOrder(ProjectActor.ALIASES.toArray(new String[0]));
        }

        @Test
        @DisplayName("alias je aditívny: NULL povolený, dĺžka 16, rola sa nemení")
        void aliasIsAdditive() {
            String sql = oneLine(read(V31));
            assertThat(sql).contains("ADD COLUMN role_alias VARCHAR(16)");
            assertThat(sql).doesNotContain("role_alias VARCHAR(16) NOT NULL");
            // D-97: „Nič sa nepremenúva.“ V31 nesmie siahať na existujúcu rolou.
            assertThat(sql).doesNotContain("ALTER COLUMN role");
            assertThat(sql).doesNotContain("DROP COLUMN role");
        }

        @Test
        @DisplayName("jeden alias v projekte práve raz, ale nealiasované riadky neobmedzene")
        void uniqueIndexIsPartial() {
            String sql = oneLine(read(V31));
            assertThat(sql).contains(
                    "CREATE UNIQUE INDEX uq_pa_project_role_alias ON project_actors (project_id, role_alias) WHERE role_alias IS NOT NULL");
        }
    }

    @Nested
    @DisplayName("project_escalation_policy")
    class PolicyTable {

        @Test
        @DisplayName("primárny kľúč je project_id, žiadny surrogate id")
        void keyedByProject() {
            String sql = oneLine(read(V31));
            assertThat(sql).contains(
                    "CREATE TABLE project_escalation_policy ( project_id BIGINT PRIMARY KEY REFERENCES projects(id) ON DELETE CASCADE");
            assertThat(sql).doesNotContain("BIGSERIAL");
        }

        @Test
        @DisplayName("vyhradené kategórie: TEXT NOT NULL s výchozím '[]'")
        void reservedCategoriesShape() {
            String sql = oneLine(read(V31));
            assertThat(sql).contains("reserved_categories TEXT NOT NULL DEFAULT '[]'");
        }

        @Test
        @DisplayName("TIMESTAMP, nie TIMESTAMPTZ (postgres profil beží s validate)")
        void timestampsHaveNoTimeZone() {
            assertThat(executableSql(read(V31))).doesNotContain("TIMESTAMPTZ");
        }

        @Test
        @DisplayName("existujúce projekty dostanú tri kategórie zo zadania ako dáta")
        void existingProjectsAreSeeded() {
            String sql = oneLine(read(V31));
            assertThat(sql).contains("[\"money\",\"dedicated-machine-install\",\"hard-rule-change\"]");
            assertThat(sql).contains("INSERT INTO project_escalation_policy (project_id, reserved_categories, mandate) SELECT p.id");
        }
    }

    @Nested
    @DisplayName("číslo migrácie")
    class Version {

        @Test
        @DisplayName("V31 je v tomto branch práve raz a žiadne číslo migrácie nie je zdvojené")
        void noCollisionOnThirtyOne() {
            List<String> files = migrationFiles();
            assertThat(files.stream().filter(n -> n.startsWith("V31__")).toList())
                    .as("V31 belongs to WIKI4AI-228 (D-97) and may exist only once")
                    .hasSize(1);

            List<Integer> versions = files.stream()
                    .map(n -> Integer.parseInt(n.substring(1, n.indexOf("__"))))
                    .toList();
            // The ladder is a contract between MRs, not a DB invariant. Owners as of
            // 2026-11-22: V30 = 230 (!4), V31 = 228 (chain, D-97), V32 = 246 (!37),
            // V33 = 218 (!43), V34 = 236 (!65, M1 — reserved on WI 6 comment 1000),
            // V35 = 213 (!72, M3 — WI 6 comments 1014/1015), V36 = 236 vrstva 2 (!85,
            // WI 6 comment 1038), V37 = wake secret encryption (!90, M3, WI 104 — WI 6
            // comment 1052), V38 = declared touches + overlap (WI 30 / WIKI4AI-220 — WI 6
            // comment 1059), V39 = runtime profil agenta (WIKI4AI-224 — WI 6 comment
            // 1069) and V40 = 236 label→native migration (!101, M1 — reserved on WI 6
            // comment 1073 BEFORE the first commit carrying it, D-104; it is the first
            // Java-based migration, so the file list above scans
            // src/main/java/db/migration too): all of those are in main. V41 = agent
            // health events and alerts (WIKI4AI-232 — reserved on WI 6 comment 1077
            // BEFORE the first commit carrying it; !107/!108 landed it) is in main.
            // V42 = 233 notification channels (M1 — reserved on WI 6 comment 1081
            // BEFORE the first commit carrying it, D-104/D-105) is in main via !109.
            // V43 = WIKI4AI-251 resource availability + overrides (M2 — reserved on WI 6
            // comment 1084 BEFORE the first commit carrying it, D-104/D-105) is in main
            // via !112. V44 = 231 MR2 per-projektové mapovanie externých stavov (M1 —
            // originally reserved as V43 on WI 6 comment 1087, renumbered to V44 on WI 6
            // comment 1092 because !112 put 251 on V43 first; the renumbering happened
            // before my merge, which is what D-105 allows — an already merged migration
            // number is never touched). V45 = WIKI4AI-251 MR2 window-bound actions (M2 —
            // reserved on WI 6 comment 1090, MR !120; the number is M2's by the director's
            // ruling D-115). V46 = 225 MR2 idempotency columns on wake_deliveries (M1 —
            // originally reserved as V45 on WI 6 comment 1096, renumbered to V46 on WI 6
            // comment 1097 per D-115 while still unmerged, which is what D-105 allows) is
            // in main. V47 = WIKI4AI-251 časť E, log výsledkov akcií
            // (resource_action_results) — M2's number, in main via !131 (merge 07b7567);
            // an already merged migration number is never touched (D-105). V48 = 238
            // approval escalation budget column on project_escalation_policy (M1 —
            // originally reserved as V47 on WI 6 comment 1117, renumbered to V48 on WI 6
            // comment 1133 because !131 landed 251 E on V47 first; the renumbering
            // happened while 238 was still unmerged, which is what D-105 allows). V48 may
            // only reach main after V47 has, and V47 is in main. A number only becomes
            // someone's after
            // a reservation on work item 6. Per D-116 this card asserts only that each
            // number exists exactly once — the frontier itself is guarded by the
            // reservations on work item 6 and by the duplicate guard below, not by a
            // "nothing above version N" pin, which must not be added or revived.
            //
            // The ordering was not cosmetic: Flyway runs with outOfOrder=false, so V37 and
            // V38 had to reach main before V39 could, and V40 had to reach main before
            // V41 could. They did — the ladder landed as !65 → !72 → !85 → !90 → !94 →
            // !101 → !107/!108 → !109 → !112 → !111 — and that is exactly why this branch
            // can put V46 on top, once V45 (!120) has landed.
            assertThat(versions)
                    .as("no migration number may be claimed twice — two files with one "
                            + "version stop Flyway at apply time on dev, not in review")
                    .doesNotHaveDuplicates();
            // D-116: the former "no number above the reserved frontier" pin (allMatch
            // v <= 47, foreign to this card, from !131) is not revived — reservations on
            // work item 6 plus the duplicate guard above are what guard the frontier.
            // The ladder this branch stands on: V47 = 251 E resource_action_results (M2,
            // 07b7567), V48 = 238 eskalácia (M1, !129), V49 = 238 auto approval policy
            // (M3, WI 6 comment 1125) — recorded here as documentation, not as a pin.
            assertThat(versions).contains(31);
        }
    }

    @Nested
    @DisplayName("mapovanie aliasu podľa D-97")
    class AliasMapping {

        @Test
        @DisplayName("observer→viewer, reviewer→worker, manager→planner, owner/director→admin")
        void mappingIsExactlyWhatD97Says() {
            assertThat(ProjectActor.roleForAlias("observer")).isEqualTo(ProjectActor.ROLE_VIEWER);
            assertThat(ProjectActor.roleForAlias("reviewer")).isEqualTo(ProjectActor.ROLE_WORKER);
            assertThat(ProjectActor.roleForAlias("worker")).isEqualTo(ProjectActor.ROLE_WORKER);
            assertThat(ProjectActor.roleForAlias("manager")).isEqualTo(ProjectActor.ROLE_PLANNER);
            assertThat(ProjectActor.roleForAlias("owner")).isEqualTo(ProjectActor.ROLE_ADMIN);
            assertThat(ProjectActor.roleForAlias("director")).isEqualTo(ProjectActor.ROLE_ADMIN);
        }

        @Test
        @DisplayName("neznámy alias vracia null, nie výnimku — volajúci musí vedieť, čo odmietnuť")
        void unknownAliasIsNotAnErrorHere() {
            assertThat(ProjectActor.roleForAlias(null)).isNull();
            assertThat(ProjectActor.roleForAlias("")).isNull();
            assertThat(ProjectActor.roleForAlias("ceo")).isNull();
            assertThat(ProjectActor.roleForAlias("  DIRECTOR ")).isEqualTo(ProjectActor.ROLE_ADMIN);
        }

        @Test
        @DisplayName("každý alias má priradenú rolu a každá rola je dosiahnuteľná aliasom")
        void aliasSetIsTotal() {
            for (String alias : ProjectActor.ALIASES) {
                assertThat(ProjectActor.roleForAlias(alias))
                        .as("alias %s must map to a role", alias).isNotNull();
            }
            assertThat(ProjectActor.ALIAS_TO_ROLE.values())
                    .containsExactlyInAnyOrder(ProjectActor.ROLE_VIEWER, ProjectActor.ROLE_WORKER,
                            ProjectActor.ROLE_WORKER, ProjectActor.ROLE_PLANNER,
                            ProjectActor.ROLE_ADMIN, ProjectActor.ROLE_ADMIN);
        }
    }

    @Nested
    @DisplayName("entita politiky")
    class PolicyEntity {

        @Test
        @DisplayName("prázdne kategórie sa nikdy neuložia ako null ani prázdny reťazec")
        void emptyCategoriesBecomeEmptyArray() {
            ProjectEscalationPolicy policy = ProjectEscalationPolicy.builder()
                    .projectId(7L)
                    .build();
            policy.setReservedCategories("");
            assertThat(policy.getReservedCategories()).isEqualTo("[]");
            policy.setReservedCategories(null);
            assertThat(policy.getReservedCategories()).isEqualTo("[]");
            policy.setReservedCategories("[\"money\"]");
            assertThat(policy.getReservedCategories()).isEqualTo("[\"money\"]");
            // updatedAt nastavuje @PrePersist/@PreUpdate — ten strážia test
            // repository, priamo z tohto balíka chránená metóda volaná byť nemôže.
        }

        @Test
        @DisplayName("toString nehodí celý mandát do logu, len jeho dĺžku")
        void toStringDoesNotDumpMandate() {
            ProjectEscalationPolicy policy = ProjectEscalationPolicy.builder()
                    .projectId(7L)
                    .mandate("Rozhoduje o rozpočte do 500 EUR mesačne.")
                    .build();
            int length = policy.getMandate().length();
            assertThat(policy.toString())
                    .doesNotContain("rozpočte")
                    .contains("mandate='" + length + " chars'");
        }
    }
}
