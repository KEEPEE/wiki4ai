package com.wiki4ai.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The grammar and the matching of the vault scopes of an API token (WIKI4AI-264).
 *
 * <p><b>The hole this names.</b> On 2026-11-24 an agent token ({@code w4a_}, actor 5)
 * read the vault entry holding the host's SSH/sudo password through
 * {@code GET /api/v1/vault/entries/{id}} and logged in over SSH. Every vault endpoint
 * asked only "which user owns this vault?" — and every agent token is bound to the same
 * user as its owner's session, so the answer was always "the right one". The rule that
 * agents must not read the vault was an instruction (D-67), and an instruction a token
 * cannot see is not a rule.
 *
 * <p><b>The grant.</b> A token sees a vault entry only when a human wrote the grant into
 * the token at issue time, in one of two shapes:
 * <ul>
 *   <li>{@code vault:read:<entryId>[,<entryId>…]} — exactly these entry ids.</li>
 *   <li>{@code vault:group:<groupPath>} — every entry whose {@code group_path} is that
 *       path or sits under it ({@code /work} covers {@code /work/db}; it does not cover
 *       the sibling {@code /work-secret} — the grant ends at a folder edge).</li>
 * </ul>
 * Anything else under {@code /api/v1/vault/**} is refused for a {@code w4a_} token with
 * 403 and the machine-readable code {@link #VAULT_SCOPE_REQUIRED}. A human session (a
 * JWT from a sign-in) is untouched — the vault is the human's own store and the frontend
 * must keep working unchanged.
 *
 * <p><b>Why the grammar lives here and nowhere else.</b> Three layers ask the same
 * question — {@code ApiTokenService} when it validates scopes at issue time,
 * {@code VaultScopeAuthorizationManager} when it refuses a request, and
 * {@code VaultController} when it filters a list to the granted entries — and a grammar
 * stated three times is a grammar that drifts, which is how the 197 hole was born
 * ("only two methods in the whole application read the SCOPE_* authorities"). One
 * parser, one matcher, one error code.
 *
 * <p><b>Case.</b> Scopes are stored lower-cased ({@code ApiTokenService.normalizeScopes}
 * and {@code storedScopes} both fold), so a {@code vault:group:/Work} scope arrives here
 * as {@code vault:group:/work}. Group matching is therefore case-insensitive: the scope
 * cannot preserve a case it never kept, and a matcher that compared case-sensitively
 * against a folded scope would silently grant nothing.
 *
 * <p><b>Whitespace.</b> Scopes are stored space-separated in {@code api_tokens.scopes},
 * so a scope token may not contain whitespace. A group path that does contain a space is
 * not expressible as a scope and is refused at issue time with a 400 naming the reason —
 * a scope that cannot be stored is worse than a refused one, because it reads as granted.
 *
 * <p><b>Trailing slash (WIKI4AI-145, follow-up to the !157 review).</b> A grant written
 * as {@code vault:group:/work/} names the same folder as {@code vault:group:/work}, but
 * the matcher used to compare the stored text literally, so the slashed form missed an
 * entry whose {@code group_path} is exactly {@code /work}. The fix is normalization, at
 * both ends of the pipe: at issue time {@code ApiTokenService} stores the canonical
 * slash-free form, and {@link #from} normalizes again when it parses a stored row, so a
 * token issued before this fix keeps working without a re-issue. The grammar is unchanged
 * — {@code /work/} was and stays well-formed. What normalization is <b>not</b> about is
 * a free prefix: the folder-edge rule stands, {@code /work} (with or without a trailing
 * slash) still does not cover the sibling {@code /work-secret}. A path that is only
 * {@code /} is left alone: stripping its slash would turn the root grant into an empty
 * one, and an empty grant is not the same grant.
 */
public final class VaultScopes {

    /** Machine-readable code carried by every vault refusal of an API token. */
    public static final String VAULT_SCOPE_REQUIRED = "VAULT_SCOPE_REQUIRED";

    /** {@code vault:read:<id>[,<id>…]} — an explicit list of entry ids. */
    public static final String VAULT_READ_PREFIX = "vault:read:";

    /** {@code vault:group:<path>} — a group_path prefix grant. */
    public static final String VAULT_GROUP_PREFIX = "vault:group:";

    /** Cap on ids in one {@code vault:read:} scope — a scope is a credential field, not a document. */
    static final int MAX_IDS_PER_SCOPE = 200;

    /** Cap on the group path length — the {@code group_path} column itself is VARCHAR(512). */
    static final int MAX_GROUP_PATH_LENGTH = 256;

    /** One positive id, no leading zeros, at most a Long's worth of digits. */
    private static final Pattern ID = Pattern.compile("^[1-9][0-9]{0,18}$");

    /** A group path: no whitespace (the storage format), no control characters, bounded length. */
    private static final Pattern GROUP_PATH = Pattern.compile("^[\\x21-\\x7e]{1," + MAX_GROUP_PATH_LENGTH + "}$");

    /**
     * Canonical form of a group path: no trailing slash (WIKI4AI-145). {@code /work/}
     * and {@code /work} name the same folder; the matcher's folder-edge rule is applied
     * to the canonical form so both spellings cover the same entries. A path of only
     * {@code /} is returned unchanged — its slash is the whole path, and an empty grant
     * would mean something else.
     */
    static String normalizeGroupPath(String path) {
        if (path == null || path.length() < 2) {
            return path;
        }
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(0, end);
    }

    /**
     * Canonical form of a whole scope string: a {@code vault:group:} scope gets its
     * path's trailing slash stripped, everything else is returned unchanged. Called by
     * {@code ApiTokenService} before a scope is stored (issue and rotation) and when it
     * re-reads a stored row, so the database converges on the canonical spelling while
     * {@link #from} normalizes once more for rows written behind the API.
     */
    public static String normalizeScope(String scope) {
        if (scope == null || !scope.startsWith(VAULT_GROUP_PREFIX)) {
            return scope;
        }
        return VAULT_GROUP_PREFIX + normalizeGroupPath(scope.substring(VAULT_GROUP_PREFIX.length()));
    }

    private final Set<Long> entryIds;
    private final List<String> groupPaths;

    private VaultScopes(Set<Long> entryIds, List<String> groupPaths) {
        this.entryIds = entryIds;
        this.groupPaths = groupPaths;
    }

    /** The empty grant: nothing is covered. What a token without vault scopes gets. */
    public static VaultScopes none() {
        return new VaultScopes(Set.of(), List.of());
    }

    /**
     * Whether a scope string (already lower-cased) is a well-formed vault scope.
     * Used by {@code ApiTokenService} to accept the grammar at issue time and to keep
     * such scopes when it re-reads a stored row.
     */
    public static boolean isWellFormed(String scope) {
        if (scope == null) {
            return false;
        }
        if (scope.startsWith(VAULT_READ_PREFIX)) {
            String ids = scope.substring(VAULT_READ_PREFIX.length());
            if (ids.isEmpty()) {
                return false;
            }
            String[] parts = ids.split(",", -1);
            if (parts.length > MAX_IDS_PER_SCOPE) {
                return false;
            }
            for (String part : parts) {
                if (!ID.matcher(part).matches()) {
                    return false;
                }
            }
            return true;
        }
        if (scope.startsWith(VAULT_GROUP_PREFIX)) {
            String path = scope.substring(VAULT_GROUP_PREFIX.length());
            return GROUP_PATH.matcher(path).matches();
        }
        return false;
    }

    /**
     * Parse the vault grants out of a token's scope list. Malformed vault scopes are
     * ignored rather than throwing: this runs on every vault request, on a scope string
     * that was validated at issue time, and a row edited behind the API must not be able
     * to turn a request into a 500.
     */
    public static VaultScopes from(Collection<String> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return none();
        }
        Set<Long> ids = new LinkedHashSet<>();
        List<String> groups = new ArrayList<>();
        for (String raw : scopes) {
            if (raw == null) {
                continue;
            }
            String scope = raw.toLowerCase(Locale.ROOT);
            if (scope.startsWith(VAULT_READ_PREFIX)) {
                for (String part : scope.substring(VAULT_READ_PREFIX.length()).split(",")) {
                    if (ID.matcher(part).matches()) {
                        ids.add(Long.parseLong(part));
                    }
                }
            } else if (scope.startsWith(VAULT_GROUP_PREFIX)) {
                String path = scope.substring(VAULT_GROUP_PREFIX.length());
                if (GROUP_PATH.matcher(path).matches()) {
                    // Normalized here too, not only at issue time: a row edited behind
                    // the API (or issued before WIKI4AI-145) may still carry the slashed
                    // spelling, and it must mean the same folder (WIKI4AI-145).
                    groups.add(normalizeGroupPath(path));
                }
            }
        }
        return new VaultScopes(ids, groups);
    }

    /** Whether this token carries any vault grant at all — the coarse gate on a vault request. */
    public boolean hasAnyGrant() {
        return !entryIds.isEmpty() || !groupPaths.isEmpty();
    }

    /** Whether an explicit {@code vault:read:} id covers this entry id. */
    public boolean grantsEntryId(Long entryId) {
        return entryId != null && entryIds.contains(entryId);
    }

    /**
     * Whether this token may read this entry: an explicit id grant, or a group prefix
     * that covers its {@code group_path}. An entry with no group path is covered only by
     * an explicit id — a group grant says "this folder", and an entry in no folder is in
     * no folder the human granted.
     */
    public boolean grantsEntry(Long entryId, String groupPath) {
        if (grantsEntryId(entryId)) {
            return true;
        }
        if (groupPath == null || groupPath.isBlank()) {
            return false;
        }
        String path = groupPath.toLowerCase(Locale.ROOT);
        for (String granted : groupPaths) {
            // Folder boundary, not raw string prefix: a grant for "/work" covers "/work"
            // and "/work/db", but must not leak "/work-secret" — the sibling folder that
            // a raw startsWith would swallow. Group paths reach this loop normalized
            // (WIKI4AI-145), so "granted" carries no trailing slash except the root
            // grant "/", whose edge is "/" itself and which covers every absolute path.
            // An entry whose stored group_path carries a trailing slash ("/work/") is
            // covered by the grant "/work" through the startsWith edge — the same folder.
            String edge = granted.endsWith("/") ? granted : granted + "/";
            if (path.equals(granted) || path.startsWith(edge)) {
                return true;
            }
        }
        return false;
    }

    /** The entry ids explicitly granted (for error messages that name what the token does have). */
    public Set<Long> grantedEntryIds() {
        return entryIds;
    }

    /** The group prefixes granted (for the same). */
    public List<String> grantedGroupPaths() {
        return groupPaths;
    }
}
