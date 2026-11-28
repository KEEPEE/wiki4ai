package com.wiki4ai.external;

import com.wiki4ai.exception.ExternalAdapterException;
import com.wiki4ai.exception.ExternalIssueNotFoundException;
import com.wiki4ai.exception.UnmappableExternalRefException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WIKI4AI-231 (MR 1): the contract of the adapter model, pinned against the
 * deterministic in-memory adapter. Every fixture is artificial (SMOKE-/DEMO-
 * prefixed) and the guards assert that no secret marker and no network
 * dependency appear in this slice — the card's first MR is model and
 * interface only, and these tests are how that stays checkable.
 */
@DisplayName("WIKI4AI-231 MR1: model a kontrakt adaptéra (bez siete)")
class ExternalIssueAdapterTest {

    private static final ExternalStatusMapping JIRA_MAPPING = ExternalStatusMapping.of(Map.of(
            "backlog", "To Do",
            "ready", "To Do",
            "running", "Rozpracované",
            "done", "Hotovo"));

    private static InMemoryExternalIssueAdapter jiraAdapter(Map<String, ExternalIssueSnapshot> seed) {
        return new InMemoryExternalIssueAdapter(ExternalSource.JIRA, JIRA_MAPPING, seed);
    }

    private static InMemoryExternalIssueAdapter githubAdapter() {
        ExternalStatusMapping mapping = ExternalStatusMapping.of(Map.of(
                "backlog", "Open",
                "done", "Closed"));
        return new InMemoryExternalIssueAdapter(ExternalSource.GITHUB, mapping, Map.of());
    }

    @Nested
    @DisplayName("externalRef obojsmerne")
    class RefRoundTrip {

        @Test
        @DisplayName("jira ref: parse → formát je presne pôvodný reťazec")
        void jiraRoundTrip() {
            InMemoryExternalIssueAdapter adapter = jiraAdapter(Map.of());
            for (String ref : List.of("SMOKE-1", "DEMO-42", "WIKI4AI-231")) {
                ExternalIssueRef parsed = adapter.parseRef(ref);
                assertThat(parsed.source()).isEqualTo(ExternalSource.JIRA);
                assertThat(parsed.externalId()).isEqualTo(ref);
                assertThat(adapter.formatRef(parsed)).isEqualTo(ref);
                assertThat(adapter.parseRef(adapter.formatRef(parsed))).isEqualTo(parsed);
            }
        }

        @Test
        @DisplayName("github ref: owner/repo#N drží round-trip")
        void githubRoundTrip() {
            InMemoryExternalIssueAdapter adapter = githubAdapter();
            String ref = "smoke-owner/smoke-repo#7";
            ExternalIssueRef parsed = adapter.parseRef(ref);
            assertThat(parsed.source()).isEqualTo(ExternalSource.GITHUB);
            assertThat(adapter.formatRef(parsed)).isEqualTo(ref);
        }

        @Test
        @DisplayName("neadresovateľný ref je explicitná chyba, nie tichý skip")
        void unaddressableRefFailsLoudly() {
            InMemoryExternalIssueAdapter adapter = jiraAdapter(Map.of());
            List<String> bad = List.of("not a ref", "smoke-owner/smoke-repo#7", "smoke-1", "SMOKE-0");
            for (String ref : bad) {
                assertThatExceptionOfType(UnmappableExternalRefException.class)
                        .as("%s is not jira grammar — must not be skipped silently", ref)
                        .isThrownBy(() -> adapter.parseRef(ref))
                        .withMessageContaining(ref)
                        .withMessageContaining("jira");
            }
            assertThatThrownBy(() -> adapter.parseRef("   "))
                    .isInstanceOf(UnmappableExternalRefException.class);
            assertThatThrownBy(() -> adapter.parseRef(null))
                    .isInstanceOf(UnmappableExternalRefException.class);
            String tooLong = "SMOKE-" + "9".repeat(ExternalIssueRef.MAX_EXTERNAL_REF_LENGTH);
            assertThatExceptionOfType(UnmappableExternalRefException.class)
                    .isThrownBy(() -> adapter.parseRef(tooLong))
                    .withMessageContaining("external_ref column");
        }

        @Test
        @DisplayName("ref patrí zdroju: github syntax na jira adapteri zlyhá explicitne")
        void sourceOwnsItsGrammar() {
            assertThatExceptionOfType(UnmappableExternalRefException.class)
                    .isThrownBy(() -> githubAdapter().parseRef("SMOKE-1"))
                    .withMessageContaining("github");
        }

        @Test
        @DisplayName("neznámy zdroj je null, nie výnimka a nie tichý default")
        void unknownSourceKeyIsNull() {
            assertThat(ExternalSource.fromKey("trello")).isNull();
            assertThat(ExternalSource.fromKey("JIRA")).isEqualTo(ExternalSource.JIRA);
            assertThat(ExternalSource.fromKey(null)).isNull();
        }
    }

    @Nested
    @DisplayName("väzba, ktorá nevedie nikam, sa ozve")
    class MissingIssueIsExplicit {

        @Test
        @DisplayName("find na well-formed ref bez externej úlohy = ExternalIssueNotFoundException")
        void findOnDanglingRefThrows() {
            InMemoryExternalIssueAdapter adapter = jiraAdapter(Map.of(
                    "SMOKE-1", new ExternalIssueSnapshot(
                            ExternalIssueRef.of(ExternalSource.JIRA, "SMOKE-1"),
                            ExternalStatus.recognized("Hotovo", "done"), "demo summary")));
            assertThat(adapter.find(adapter.parseRef("SMOKE-1")).summary()).isEqualTo("demo summary");
            assertThatExceptionOfType(ExternalIssueNotFoundException.class)
                    .isThrownBy(() -> adapter.find(adapter.parseRef("SMOKE-999")))
                    .withMessageContaining("SMOKE-999");
        }
    }

    @Nested
    @DisplayName("neznámy externý stav sa nestratí")
    class StatusIsNeverLost {

        @Test
        @DisplayName("parseStatus neznámy stav: recognized=false a raw zostáva čitateľné")
        void unknownStatusKeepsItsRawValue() {
            ExternalStatus status = jiraAdapter(Map.of()).parseStatus("In Smoke Testing");
            assertThat(status.recognized()).isFalse();
            assertThat(status.raw()).isEqualTo("In Smoke Testing");
            assertThat(status.wikiStatus()).isNull();
        }

        @Test
        @DisplayName("model odmietne vynovenú mapu pri neznámom stave")
        void unknownStatusCannotCarryAnInventedWikiStatus() {
            assertThatThrownBy(() -> new ExternalStatus("In Smoke Testing", false, "done"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> ExternalStatus.recognized("Hotovo", null))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("compare so neznámym externým stavom = UNKNOWN_EXTERNAL_STATUS, raw aj očakávaný stav v výsledku")
        void comparisonSurfacesUnknownStatus() {
            ExternalStatus unknown = jiraAdapter(Map.of()).parseStatus("In Smoke Testing");
            ExternalIssueAdapter.StatusComparison comparison =
                    jiraAdapter(Map.of()).compareStatus("done", unknown);
            assertThat(comparison.match()).isEqualTo(ExternalIssueAdapter.StatusMatch.UNKNOWN_EXTERNAL_STATUS);
            assertThat(comparison.externalRaw()).isEqualTo("In Smoke Testing");
            assertThat(comparison.mappedExternalStatus()).isEqualTo("Hotovo");
        }
    }

    @Nested
    @DisplayName("porovnanie stavov menuje každý výsledok")
    class ComparisonOutcomes {

        @Test
        @DisplayName("in sync / drift / unmapped — všetky tri sú čitateľné výsledky")
        void everyOutcomeIsNamed() {
            InMemoryExternalIssueAdapter adapter = jiraAdapter(Map.of());

            assertThat(adapter.compareStatus("done", adapter.parseStatus("Hotovo")).match())
                    .isEqualTo(ExternalIssueAdapter.StatusMatch.IN_SYNC);
            assertThat(adapter.compareStatus("running", adapter.parseStatus("Rozpracované")).match())
                    .isEqualTo(ExternalIssueAdapter.StatusMatch.IN_SYNC);

            ExternalIssueAdapter.StatusComparison drift =
                    adapter.compareStatus("done", adapter.parseStatus("To Do"));
            assertThat(drift.match()).isEqualTo(ExternalIssueAdapter.StatusMatch.DRIFT);
            assertThat(drift.externalRaw()).isEqualTo("To Do");
            assertThat(drift.mappedExternalStatus()).isEqualTo("Hotovo");

            ExternalIssueAdapter.StatusComparison unmapped =
                    adapter.compareStatus("review", ExternalStatus.recognized("In Review", "review"));
            assertThat(unmapped.match()).isEqualTo(ExternalIssueAdapter.StatusMatch.UNMAPPED_WIKI_STATUS);
            assertThat(unmapped.wikiStatus()).isEqualTo("review");
        }

        @Test
        @DisplayName("kľúče mapovania sú bez ohľadu na veľkosť písmen")
        void mappingKeysAreCaseInsensitive() {
            assertThat(JIRA_MAPPING.externalFor("DONE")).isEqualTo("Hotovo");
            assertThat(JIRA_MAPPING.wikiFor("Rozpracované")).isEqualTo("running");
            assertThat(JIRA_MAPPING.externalFor("blocked")).isNull();
            assertThat(JIRA_MAPPING.wikiFor("Nope")).isNull();
        }
    }

    /**
     * MR 2 adaptation (stated in the MR too): this guardian keeps guarding
     * the MODEL and INTERFACE slice — the top-level {@code external} package,
     * scanned non-recursively on purpose. The real Jira/GitHub adapters bring
     * a transport legitimately and therefore live in the separate
     * {@code external.live} package, guarded there by
     * LiveAdapterSecretGuardTest (no secret literal, no host, no URL in code;
     * credentials only via configuration). Deleting this scan because "MR 2
     * has HTTP now" would silently unguard the model — adapting the boundary
     * is what keeps it meaningful.
     */
    @Nested
    @DisplayName("hranica modelu: žiadna sieť, žiadne tajomstvá (live adaptéry strážene samostatne)")
    class NoNetworkBoundary {

        /** Tokens that would mean a transport or a credential entered this slice. */
        private static final List<String> FORBIDDEN = List.of(
                "java.net", "HttpClient", "RestTemplate", "WebClient", "OkHttp",
                "HttpURLConnection", "Socket", "://", "Bearer", "PRIVATE-TOKEN",
                "apiKey", "password");

        private List<Path> sliceSources() throws IOException {
            Path production = Paths.get("src/main/java/com/wiki4ai/external");
            assertThat(production).as("external package must exist").isDirectory();
            List<Path> files;
            try (Stream<Path> stream = Files.list(production)) {
                files = stream.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            }
            // Dolná medza: prázdny scan by bol zelený bez jediného tvrdenia.
            assertThat(files).as("the model+interface slice must be scanned").hasSizeGreaterThanOrEqualTo(6);
            // The scan is deliberately non-recursive: the live adapters (MR 2)
            // sit in external/live and are guarded by their own secret guard —
            // this slice stays transport-free, that one stays secret-free.
            assertThat(Paths.get("src/main/java/com/wiki4ai/external/live"))
                    .as("live adapters must live in their own package").isDirectory();
            assertThat(files).noneMatch(p -> p.toString().contains("live"));
            for (String name : List.of("ExternalAdapterException.java",
                    "UnmappableExternalRefException.java", "ExternalIssueNotFoundException.java")) {
                files = java.util.stream.Stream.concat(files.stream(),
                        Stream.of(Paths.get("src/main/java/com/wiki4ai/exception", name))).toList();
            }
            files = java.util.stream.Stream.concat(files.stream(),
                    Stream.of(Paths.get("src/test/java/com/wiki4ai/external/InMemoryExternalIssueAdapter.java")))
                    .toList();
            return files;
        }

        @Test
        @DisplayName("ani model, ani rozhranie, ani fake neobsahujú HTTP klient, URL ani tajomstvo")
        void sliceCarriesNoTransportOrSecret() throws IOException {
            for (Path file : sliceSources()) {
                assertThat(file).as("every slice file must exist").isRegularFile();
                String source = Files.readString(file);
                for (String token : FORBIDDEN) {
                    assertThat(source)
                            .as("%s must not depend on transport or secrets", file.getFileName())
                            .doesNotContain(token);
                }
            }
        }

        @Test
        @DisplayName("výstupné správy kontraktu neobsahujú tajomstvá — len umelé smoke-/demo- hodnoty")
        void renderedFailuresAreSecretFree() {
            InMemoryExternalIssueAdapter adapter = jiraAdapter(Map.of());
            StringBuilder rendered = new StringBuilder();
            try {
                adapter.parseRef("smoke-owner/smoke-repo#7");
            } catch (ExternalAdapterException e) {
                rendered.append(e.getMessage());
            }
            try {
                adapter.find(adapter.parseRef("SMOKE-999"));
            } catch (ExternalAdapterException e) {
                rendered.append(e.getMessage());
            }
            String out = rendered.toString();
            assertThat(out).contains("SMOKE-999");
            assertThat(out).doesNotContain("Bearer").doesNotContain("://")
                    .doesNotContain("PRIVATE-TOKEN").doesNotContain("token=");
        }
    }
}
