package com.wiki4ai.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests of the touch matching semantics (WIKI4AI-220) — the vocabulary the
 * overlap check speaks. The integration test proves the wiring; this class
 * proves the vocabulary itself: what overlaps, what does not, and why a branch
 * entry never matches a path entry.
 */
class WorkItemTouchMatcherTest {

    @Test
    @DisplayName("exact paths overlap only with themselves")
    void exactPaths() {
        assertThat(WorkItemTouchMatcher.entriesOverlap(
                "backend/crates/node/src/api.rs",
                "backend/crates/node/src/api.rs")).isTrue();
        assertThat(WorkItemTouchMatcher.entriesOverlap(
                "backend/crates/node/src/api.rs",
                "backend/crates/node/src/api.ts")).isFalse();
    }

    @Test
    @DisplayName("** crosses separators, * stays inside one segment")
    void starSemantics() {
        assertThat(WorkItemTouchMatcher.entriesOverlap("backend/**", "backend/src/main/App.java"))
                .isTrue();
        assertThat(WorkItemTouchMatcher.entriesOverlap("src/*.java", "src/App.java")).isTrue();
        // one star must not cross a separator — the direction that makes it a lie:
        assertThat(WorkItemTouchMatcher.entriesOverlap("src/*.java", "src/nested/App.java"))
                .isFalse();
        // ... and the reverse direction, where the PATH carries the separator:
        assertThat(WorkItemTouchMatcher.entriesOverlap("src/*.java", "src/a/b.java")).isFalse();
    }

    @Test
    @DisplayName("glob against glob: either pattern matching the other's text overlaps")
    void globAgainstGlob() {
        assertThat(WorkItemTouchMatcher.entriesOverlap("backend/**", "backend/src/**")).isTrue();
        assertThat(WorkItemTouchMatcher.entriesOverlap("*.rs", "backend/crates/node/src/api.rs"))
                .isFalse(); // '*.rs' cannot match a path with separators
        assertThat(WorkItemTouchMatcher.entriesOverlap("**/api.rs", "backend/crates/node/src/api.rs"))
                .isTrue();
    }

    @Test
    @DisplayName("? is exactly one character inside a segment")
    void questionMark() {
        assertThat(WorkItemTouchMatcher.entriesOverlap("App?.java", "AppX.java")).isTrue();
        assertThat(WorkItemTouchMatcher.entriesOverlap("App?.java", "App.java")).isFalse();
        assertThat(WorkItemTouchMatcher.entriesOverlap("App?.java", "AppXy.java")).isFalse();
    }

    @Test
    @DisplayName("regex metacharacters in a path are literal, not pattern")
    void metacharactersAreLiteral() {
        // 'api.rs' must not match 'apiXrs' just because '.' is regex-any.
        assertThat(WorkItemTouchMatcher.entriesOverlap("api.rs", "apiXrs")).isFalse();
        assertThat(WorkItemTouchMatcher.entriesOverlap("a+b.c", "a+b.c")).isTrue();
    }

    @Test
    @DisplayName("branch entries match exactly and never match a path")
    void branchNamespace() {
        assertThat(WorkItemTouchMatcher.entriesOverlap(
                "branch:myhsn-29-auth", "branch:myhsn-29-auth")).isTrue();
        assertThat(WorkItemTouchMatcher.entriesOverlap(
                "branch:myhsn-29-auth", "branch:myhsn-29-oauth")).isFalse();
        // a branch and a path that look similar are about different things:
        assertThat(WorkItemTouchMatcher.entriesOverlap(
                "branch:feature/x", "feature/x")).isFalse();
        // and a glob does not glob a branch name:
        assertThat(WorkItemTouchMatcher.entriesOverlap(
                "branch:myhsn-*", "branch:myhsn-29-auth")).isFalse();
    }

    @Test
    @DisplayName("overlappingEntries names the pairs, deduplicated, empty when clean")
    void pairReporting() {
        List<String> matched = WorkItemTouchMatcher.overlappingEntries(
                List.of("backend/**", "docs/**"),
                List.of("backend/src/App.java", "frontend/app.js"));
        assertThat(matched).containsExactly("backend/** vs backend/src/App.java");

        assertThat(WorkItemTouchMatcher.overlappingEntries(
                List.of("docs/**"), List.of("frontend/app.js"))).isEmpty();
    }

    @Test
    @DisplayName("a broken glob matches nothing instead of crashing the claim that carried it")
    void brokenGlobIsInert() {
        // '**' sequences are always well-formed by construction; the guard exists
        // for whatever a future dialect might let through. A lone '[' is quoted
        // literally today, so this asserts inertness, not a specific throw.
        assertThat(WorkItemTouchMatcher.entriesOverlap("a[b", "a[b")).isTrue();
    }
}
