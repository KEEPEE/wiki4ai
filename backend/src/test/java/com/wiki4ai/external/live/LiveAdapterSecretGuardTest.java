package com.wiki4ai.external.live;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-231 MR2: the guard that replaced MR 1's blanket no-network rule for
 * this slice. MR 2 legitimately brings a transport, so the model+interface
 * slice keeps the old guardian (ExternalIssueAdapterTest.NoNetworkBoundary)
 * and THIS class guards the live slice instead: no credential literal, no
 * host, no URL scheme in production code — the base URL and the token arrive
 * only as configuration properties, and the environment variable names are
 * the documented ones.
 */
@DisplayName("WIKI4AI-231 MR2: live balík nesmie obsahovať tajomstvo ani hostiteľa")
class LiveAdapterSecretGuardTest {

    /**
     * A token literal, a real host or an inline URL in this slice would each
     * mean a secret or a hardcoded tracker entered production code. "Bearer"
     * and "Basic" are header schemes, not secrets — the credential itself is
     * what must never appear.
     */
    private static final List<String> FORBIDDEN = List.of(
            "://", "ghp_", "github_pat_", "glpat-", "atlassian.net", "github.com",
            "apiKey", "api_key", "password", "secret-token", "Bearer smoke",
            "Basic smoke");

    private List<Path> liveSources() throws IOException {
        Path dir = Paths.get("src/main/java/com/wiki4ai/external/live");
        assertThat(dir).as("live adapter package must exist").isDirectory();
        List<Path> files;
        try (Stream<Path> stream = Files.list(dir)) {
            files = stream.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
        // Dolná medza: prázdny scan by bol zelený bez jediného tvrdenia.
        assertThat(files).as("the live adapter slice must be scanned")
                .hasSizeGreaterThanOrEqualTo(5);
        return files;
    }

    @Test
    @DisplayName("žiadny literál tokenu, žiadne URL, žiadna doména v produkčnom kóde adaptérov")
    void liveSliceCarriesNoSecretOrHost() throws IOException {
        for (Path file : liveSources()) {
            String source = Files.readString(file);
            for (String token : FORBIDDEN) {
                assertThat(source)
                        .as("%s must not contain '%s' — configuration carries it, not code",
                                file.getFileName(), token)
                        .doesNotContain(token);
            }
        }
    }

    @Test
    @DisplayName("tajomstvá prichádzajú iba z prostredia; blok external má prázdne výchozie a žiadne URL")
    void configurationComesFromEnvironmentOnly() throws IOException {
        String yml = readResource("application.yml");
        assertThat(yml).contains("${WIKI4AI_JIRA_TOKEN:}").contains("${WIKI4AI_GITHUB_TOKEN:}");
        int start = yml.indexOf("  external:\n");
        assertThat(start).as("wiki4ai.external block must exist").isNotEqualTo(-1);
        String block = yml.substring(start, yml.indexOf("\nembedding:", start));
        assertThat(block).as("no inline URL in the external config block").doesNotContain("://");
        assertThat(block).contains("${WIKI4AI_JIRA_BASE_URL:}")
                .contains("${WIKI4AI_GITHUB_BASE_URL:}");
    }

    private static String readResource(String name) throws IOException {
        try (InputStream stream = LiveAdapterSecretGuardTest.class.getClassLoader()
                .getResourceAsStream(name)) {
            assertThat(stream).as("%s must be on the classpath", name).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
