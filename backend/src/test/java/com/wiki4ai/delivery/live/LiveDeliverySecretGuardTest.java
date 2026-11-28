package com.wiki4ai.delivery.live;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * WIKI4AI-225 MR2: the secret guard of the live delivery slice — the WIKI4AI-231
 * arrangement repeated. MR2 legitimately brings transports, so the model and
 * interface keep their own guardian ({@code AgentDeliveryAdapterTest
 * $NoNetworkBoundary}, unchanged) and THIS class guards {@code delivery.live}:
 * no credential literal, no host, no URL scheme in production code. Addresses
 * and secrets arrive only through {@code actor_wake_configs}, never through a
 * source file, and no webhook URL exists in this repository.
 */
@DisplayName("WIKI4AI-225 MR2: live balík doručovania nesmie obsahovať tajomstvo ani hostiteľa")
class LiveDeliverySecretGuardTest {

    private static final List<String> FORBIDDEN = List.of(
            "://", "ghp_", "github_pat_", "glpat-", "atlassian.net", "github.com",
            "apiKey", "api_key", "password", "secret-token", "Bearer", "PRIVATE-TOKEN",
            "X-Wiki4AI-Signature");

    private List<Path> liveSources() throws IOException {
        Path dir = Paths.get("src/main/java/com/wiki4ai/delivery/live");
        assertThat(dir).as("the live delivery package must exist").isDirectory();
        List<Path> files;
        try (Stream<Path> stream = Files.list(dir)) {
            files = stream.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
        // Dolná medza: prázdny scan by bol zelený bez jediného tvrdenia.
        assertThat(files).as("the live delivery slice must be scanned")
                .hasSizeGreaterThanOrEqualTo(5);
        return files;
    }

    @Test
    @DisplayName("žiadny literál tokenu, žiadne URL, žiadna doména v produkčnom kóde live adaptérov")
    void liveSliceCarriesNoSecretOrHost() throws IOException {
        for (Path file : liveSources()) {
            String source = Files.readString(file);
            for (String token : FORBIDDEN) {
                assertThat(source)
                        .as("%s must not contain '%s' — actor_wake_configs carries it, not code",
                                file.getFileName(), token)
                        .doesNotContain(token);
            }
        }
    }

    @Test
    @DisplayName("testy live balíka používajú iba reserved .invalid domény")
    void testsUseReservedDomainsOnly() throws IOException {
        Path dir = Paths.get("src/test/java/com/wiki4ai/delivery/live");
        try (Stream<Path> stream = Files.list(dir)) {
            // The guard names the real hosts precisely to forbid them; it is the
            // one file whose own text may contain them.
            List<Path> files = stream.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.getFileName().toString().equals("LiveDeliverySecretGuardTest.java"))
                    .toList();
            assertThat(files).hasSizeGreaterThanOrEqualTo(3);
            for (Path file : files) {
                String source = Files.readString(file);
                for (String host : List.of("atlassian.net", "github.com", "google.com")) {
                    assertThat(source).doesNotContain(host);
                }
            }
        }
    }
}
