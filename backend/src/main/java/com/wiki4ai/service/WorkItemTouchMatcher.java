package com.wiki4ai.service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The matching semantics of declared touches (WIKI4AI-220).
 *
 * <h2>What an entry is</h2>
 * A touch entry is one of two namespaces, and the prefix says which:
 * <ul>
 *   <li>{@code branch:<name>} — a git branch. Compared by exact string equality.
 *       A branch is not a path: globbing it would invent structure git does not
 *       have (branch names may contain slashes that mean nothing hierarchical).</li>
 *   <li>anything else — a path glob. {@code **} crosses path separators,
 *       {@code *} stays inside one segment, {@code ?} is one character inside a
 *       segment. A bare path with no metacharacters is an exact path, which is
 *       what makes the card's acceptance ("prekryv api.rs") work without any
 *       glob at all.</li>
 * </ul>
 * The two namespaces never match each other: a branch entry and a path entry
 * that look similar are about different things.
 *
 * <h2>Glob against glob</h2>
 * Two declared globs overlap when either one matches the other's raw text:
 * {@code backend/**} vs {@code backend/src/**} overlaps because the first
 * pattern matches the second's string. This is deliberately not a formal
 * intersection of two glob languages — computing that is a research project,
 * and the card's purpose is a warning an agent acts on, not a proof. The
 * one-directional test errs toward warning: a false overlap costs one look at
 * the other item, a missed overlap costs the merge conflict the card exists
 * to prevent.
 *
 * <h2>What this class is not</h2>
 * It does not consult the filesystem and never will: wiki4ai does not host the
 * code, the managers declare what they touch. The declaration is the contract.
 */
final class WorkItemTouchMatcher {

    static final String BRANCH_PREFIX = "branch:";

    private WorkItemTouchMatcher() {
    }

    /** True when the entry names a branch rather than a path glob. */
    static boolean isBranch(String entry) {
        return entry != null && entry.startsWith(BRANCH_PREFIX);
    }

    /**
     * The pairs that overlap, as "A vs B" readable strings (deduplicated, order of
     * A's entries first). Empty means no overlap. The strings are what the warning
     * and the event payload carry, so a holder sees WHICH entries collided, not
     * just that two lists collided.
     */
    static List<String> overlappingEntries(List<String> mine, List<String> others) {
        List<String> matched = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String a : mine) {
            for (String b : others) {
                if (entriesOverlap(a, b) && seen.add(a + "\u0000" + b)) {
                    matched.add(a + " vs " + b);
                }
            }
        }
        return matched;
    }

    /** One pair of entries: same namespace and one matches the other. */
    static boolean entriesOverlap(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        if (isBranch(a) != isBranch(b)) {
            return false;
        }
        if (isBranch(a)) {
            return a.equals(b);
        }
        return matches(a, b) || matches(b, a);
    }

    /** Does {@code pattern} (a glob) match the literal text of {@code candidate}? */
    private static boolean matches(String pattern, String candidate) {
        if (!hasGlobChars(pattern)) {
            return pattern.equals(candidate);
        }
        try {
            return globToRegex(pattern).matcher(candidate).matches();
        } catch (PatternSyntaxException e) {
            // A glob this broken matches nothing rather than crashing the claim that
            // carried it; the write path validates shape, so this is the belt after
            // the braces — and a malformed pattern must never take down an operation.
            return false;
        }
    }

    private static boolean hasGlobChars(String entry) {
        return entry.indexOf('*') >= 0 || entry.indexOf('?') >= 0;
    }

    /**
     * Glob → regex. {@code **} becomes {@code .*}, a single {@code *} becomes
     * {@code [^/]*}, {@code ?} becomes {@code [^/]}; everything else is quoted
     * literally. Consecutive stars collapse so {@code ***} behaves as {@code **}.
     */
    static Pattern globToRegex(String glob) {
        StringBuilder regex = new StringBuilder(glob.length() * 2 + 4);
        int i = 0;
        int literalStart = 0;
        while (i < glob.length()) {
            char c = glob.charAt(i);
            if (c != '*' && c != '?') {
                i++;
                continue;
            }
            if (literalStart < i) {
                appendLiteral(regex, glob.substring(literalStart, i));
            }
            if (c == '*') {
                int stars = 0;
                while (i < glob.length() && glob.charAt(i) == '*') {
                    stars++;
                    i++;
                }
                regex.append(stars >= 2 ? ".*" : "[^/]*");
            } else {
                regex.append("[^/]");
                i++;
            }
            literalStart = i;
        }
        if (literalStart < glob.length()) {
            appendLiteral(regex, glob.substring(literalStart));
        }
        return Pattern.compile(regex.toString());
    }

    private static void appendLiteral(StringBuilder regex, String literal) {
        regex.append(Pattern.quote(literal));
    }
}
