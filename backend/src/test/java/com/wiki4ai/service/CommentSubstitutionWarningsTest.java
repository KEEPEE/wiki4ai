package com.wiki4ai.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link CommentSubstitutionWarnings} (WIKI4AI-243) — the advisory
 * trace detector, tested as a pure function over body text.
 *
 * <p>
 * The two incident bodies these tests replay are the real shape of the damage: an
 * agent wrote a comment through {@code python3 -c "..."} with backticked identifiers,
 * the shell substituted them away, and the stored text lost the identifiers and grew a
 * double space exactly where each one had been.
 */
@DisplayName("CommentSubstitutionWarnings (WIKI4AI-243): traces of failed shell substitution")
class CommentSubstitutionWarningsTest {

    @Test
    @DisplayName("a clean body produces no warnings at all")
    void cleanBodyIsSilent() {
        List<String> warnings = CommentSubstitutionWarnings.detect(
                "Implementácia je na vetve wiki4ai-243, testy sú green. MR otvorím do main.");
        assertThat(warnings).isEmpty();
    }

    @Test
    @DisplayName("the incident shape: a removed `code` span leaves a double space")
    void doubleSpaceIsReported() {
        List<String> warnings = CommentSubstitutionWarnings.detect(
                "Použil  príkaz a pomohlo.");
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0))
                .contains("double space")
                .contains("--body-file")
                .contains("<< 'EOF'");
    }

    @Test
    @DisplayName("the card's own example '—  pri' is reported")
    void cardExampleIsReported() {
        assertThat(CommentSubstitutionWarnings.detect("Výsledok —  pri bežnom behu.")).isNotEmpty();
    }

    @Test
    @DisplayName("an empty inline-code span is reported")
    void emptyBacktickPairIsReported() {
        assertThat(CommentSubstitutionWarnings.detect("Nápoveda `` už bez názvu.")).hasSize(1);
    }

    @Test
    @DisplayName("double spaces inside a fenced code block are formatting, not a trace")
    void fencedCodeIsExcluded() {
        String body = "Postup:\n```\ncurl -X POST   --data @body.json   http://host/api\n```\nHotovo.";
        assertThat(CommentSubstitutionWarnings.detect(body)).isEmpty();
    }

    @Test
    @DisplayName("double spaces inside inline code are formatting, not a trace")
    void inlineCodeIsExcluded() {
        assertThat(CommentSubstitutionWarnings.detect("Spusť  `mvn  test`  a hotovo.")).isEmpty();
    }

    @Test
    @DisplayName("a four-space-indented code line is excluded")
    void indentedCodeIsExcluded() {
        assertThat(CommentSubstitutionWarnings.detect("Pozn:\n    align   columns   here")).isEmpty();
    }

    @Test
    @DisplayName("leading and trailing space runs are not traces")
    void edgeRunsAreExcluded() {
        assertThat(CommentSubstitutionWarnings.detect("  two leading words")).isEmpty();
        assertThat(CommentSubstitutionWarnings.detect("two trailing words  ")).isEmpty();
    }

    @Test
    @DisplayName("at most three warnings are reported however many traces there are")
    void warningsAreCapped() {
        String body = "a  b\nc  d\ne  f\ng  h\ni  j";
        assertThat(CommentSubstitutionWarnings.detect(body)).hasSize(3);
    }

    @Test
    @DisplayName("null and empty bodies are clean, not errors")
    void nullAndEmptyAreClean() {
        assertThat(CommentSubstitutionWarnings.detect(null)).isEmpty();
        assertThat(CommentSubstitutionWarnings.detect("")).isEmpty();
    }
}
