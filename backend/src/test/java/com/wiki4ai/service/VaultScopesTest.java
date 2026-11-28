package com.wiki4ai.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WIKI4AI-264: the vault grant grammar and matcher, tested at the unit level so the
 * edge cases (empty lists, malformed ids, case, ungrouped entries) are pinned where
 * they are defined. The end-to-end half of the rule lives in
 * {@code VaultAgentScopeIntegrationTest}.
 */
class VaultScopesTest {

    // ── grammar ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("well-formed vault scopes are accepted")
    void acceptsWellFormedScopes() {
        assertTrue(VaultScopes.isWellFormed("vault:read:24"));
        assertTrue(VaultScopes.isWellFormed("vault:read:24,89,90"));
        assertTrue(VaultScopes.isWellFormed("vault:group:/work"));
        assertTrue(VaultScopes.isWellFormed("vault:group:/Work/Db"));
        assertTrue(VaultScopes.isWellFormed("vault:group:attic"));
    }

    @Test
    @DisplayName("malformed vault scopes are refused, not silently ignored")
    void refusesMalformedScopes() {
        assertFalse(VaultScopes.isWellFormed("vault:read:"));
        assertFalse(VaultScopes.isWellFormed("vault:read:abc"));
        assertFalse(VaultScopes.isWellFormed("vault:read:24,,89"));
        assertFalse(VaultScopes.isWellFormed("vault:read:0"));
        assertFalse(VaultScopes.isWellFormed("vault:read:-5"));
        assertFalse(VaultScopes.isWellFormed("vault:read:24, 89")); // space breaks the storage format
        assertFalse(VaultScopes.isWellFormed("vault:group:"));
        assertFalse(VaultScopes.isWellFormed("vault:group:/a b"));   // space breaks the storage format
        assertFalse(VaultScopes.isWellFormed("vault:write:24"));     // no write grant exists
        assertFalse(VaultScopes.isWellFormed("vault:"));
        assertFalse(VaultScopes.isWellFormed("read"));
        assertFalse(VaultScopes.isWellFormed(null));
    }

    @Test
    @DisplayName("a read scope with more ids than the cap is refused")
    void refusesOversizedIdList() {
        String many = "vault:read:" + String.join(",", java.util.Collections.nCopies(
                VaultScopes.MAX_IDS_PER_SCOPE + 1, "1"));
        assertFalse(VaultScopes.isWellFormed(many));
    }

    // ── matching ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("an id grant covers exactly the named entries")
    void idGrantCoversNamedEntries() {
        VaultScopes scopes = VaultScopes.from(List.of("read", "vault:read:24,89"));
        assertTrue(scopes.hasAnyGrant());
        assertTrue(scopes.grantsEntry(24L, "/anything"));
        assertTrue(scopes.grantsEntry(89L, null));
        assertFalse(scopes.grantsEntry(25L, "/anything"));
    }

    @Test
    @DisplayName("a group grant covers the folder and its descendants, case-insensitively")
    void groupGrantCoversDescendants() {
        // Scopes arrive folded to lower case (ApiTokenService.normalizeScopes), and the
        // matcher must still cover a group_path written with capitals.
        VaultScopes scopes = VaultScopes.from(List.of("vault:group:/Work"));
        assertTrue(scopes.grantsEntry(1L, "/Work"));
        assertTrue(scopes.grantsEntry(2L, "/work/db"));
        assertTrue(scopes.grantsEntry(3L, "/WORK"));
        assertFalse(scopes.grantsEntry(4L, "/personal"));
        assertFalse(scopes.grantsEntry(5L, "/workx")); // prefix is a folder edge, not a string trick
    }

    @Test
    @DisplayName("an entry with no group path is covered only by an explicit id")
    void ungroupedEntryNeedsAnId() {
        VaultScopes scopes = VaultScopes.from(List.of("vault:group:/work"));
        assertFalse(scopes.grantsEntry(7L, null));
        assertFalse(scopes.grantsEntry(7L, "  "));
    }

    @Test
    @DisplayName("no vault scopes means no grant — the default-deny default")
    void noGrantsByDefault() {
        VaultScopes scopes = VaultScopes.from(List.of("read", "write"));
        assertFalse(scopes.hasAnyGrant());
        assertFalse(scopes.grantsEntry(1L, "/work"));
        assertFalse(VaultScopes.from(null).hasAnyGrant());
        assertFalse(VaultScopes.none().hasAnyGrant());
    }

    @Test
    @DisplayName("malformed vault scopes in a stored row grant nothing (row edited behind the API)")
    void malformedStoredScopesGrantNothing() {
        VaultScopes scopes = VaultScopes.from(List.of("vault:read:abc", "vault:group:"));
        assertFalse(scopes.hasAnyGrant());
        assertFalse(scopes.grantsEntry(1L, "/x"));
    }

    // ── trailing slash (WIKI4AI-145, follow-up to the !157 review) ───────────

    @Test
    @DisplayName("a group grant written with a trailing slash covers the folder itself and its descendants")
    void trailingSlashGrantCoversTheFolderItself() {
        // The review's exact miss: 'vault:group:/work/' had to cover an entry whose
        // group_path is exactly '/work', not only '/work/child'.
        VaultScopes scopes = VaultScopes.from(List.of("vault:group:/work/"));
        assertTrue(scopes.hasAnyGrant());
        assertTrue(scopes.grantsEntry(1L, "/work"));
        assertTrue(scopes.grantsEntry(2L, "/work/child"));
        assertTrue(scopes.grantsEntry(3L, "/Work")); // case folding unchanged by normalization
        assertFalse(scopes.grantsEntry(4L, "/personal"));
        assertFalse(scopes.grantsEntry(5L, null));
    }

    @Test
    @DisplayName("the trailing slash does not move the sibling boundary: /work/ still misses /work-secret")
    void trailingSlashGrantKeepsTheSiblingBoundary() {
        // Normalization is about the trailing slash only, never about a free prefix:
        // the boundary the 264 review pinned must hold for the slashed spelling too.
        VaultScopes slashed = VaultScopes.from(List.of("vault:group:/work/"));
        assertFalse(slashed.grantsEntry(1L, "/work-secret"));
        assertFalse(slashed.grantsEntry(2L, "/workx"));
        assertFalse(slashed.grantsEntry(3L, "/work-secret/child"));
        VaultScopes plain = VaultScopes.from(List.of("vault:group:/work"));
        assertFalse(plain.grantsEntry(4L, "/work-secret"));
    }

    @Test
    @DisplayName("an entry whose stored group_path carries a trailing slash is covered by either spelling")
    void entrySideTrailingSlashIsCoveredByBothSpellings() {
        // The DB does not forbid a group_path ending in '/' (VaultEntryRequestDTO only
        // bounds its length), so pin what the folder-edge rule already gives: the entry
        // '/work/' is the folder '/work' and both grant spellings reach it — while the
        // sibling '/work-secret/' stays out of both.
        VaultScopes plain = VaultScopes.from(List.of("vault:group:/work"));
        assertTrue(plain.grantsEntry(1L, "/work/"));
        assertTrue(plain.grantsEntry(2L, "/work/child/"));
        assertFalse(plain.grantsEntry(3L, "/work-secret/"));
        VaultScopes slashed = VaultScopes.from(List.of("vault:group:/work/"));
        assertTrue(slashed.grantsEntry(4L, "/work/"));
        assertTrue(slashed.grantsEntry(5L, "/work/child/"));
        assertFalse(slashed.grantsEntry(6L, "/work-secret/"));
    }

    @Test
    @DisplayName("normalization strips the trailing slash from a group scope and touches nothing else")
    void normalizeScopeIsPrecise() {
        assertEquals("vault:group:/work", VaultScopes.normalizeScope("vault:group:/work/"));
        assertEquals("vault:group:/work", VaultScopes.normalizeScope("vault:group:/work"));
        // idempotent — a normalized scope normalizes to itself
        assertEquals("vault:group:/work", VaultScopes.normalizeScope(VaultScopes.normalizeScope("vault:group:/work/")));
        // non-group scopes pass through untouched
        assertEquals("vault:read:24,89", VaultScopes.normalizeScope("vault:read:24,89"));
        assertEquals("read", VaultScopes.normalizeScope("read"));
        assertEquals("admin:resources", VaultScopes.normalizeScope("admin:resources"));
    }

    @Test
    @DisplayName("the root grant '/' is not normalized away and keeps its current meaning")
    void rootGrantIsLeftAlone() {
        // Current behaviour, pinned rather than changed: 'vault:group:/' is well-formed
        // and covers every absolute group_path. Stripping its only slash would turn the
        // root grant into an empty one — a different grant, so normalization must not.
        assertTrue(VaultScopes.isWellFormed("vault:group:/"));
        assertEquals("vault:group:/", VaultScopes.normalizeScope("vault:group:/"));
        VaultScopes scopes = VaultScopes.from(List.of("vault:group:/"));
        assertTrue(scopes.grantsEntry(1L, "/work"));
        assertTrue(scopes.grantsEntry(2L, "/"));
        assertFalse(scopes.grantsEntry(3L, null));
    }
}
