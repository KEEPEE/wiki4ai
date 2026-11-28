package com.wiki4ai.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The grammar of a project's automatic approval policy (WIKI4AI-238 zvysek, V49).
 *
 * <p>A policy is a comma-separated list of rules. The only rule shapes the grammar
 * accepts are {@code allow:<glob>} and {@code deny:<glob>}, matched against the
 * {@code command} text of an {@code approval_request} comment. The card's example,
 * "povolenia sandboxu vzdy povolit", is written {@code allow:escalate sandbox*} —
 * every request whose command starts with "escalate sandbox" is decided without a
 * human and recorded as auto-resolved.
 *
 * <p>First match wins, left to right, so a project can carve exceptions in front of
 * a broad rule: {@code deny:rm -rf*, allow:escalate sandbox*}. The glob is the tiny
 * one the card needs and nothing more: {@code *} matches any run of characters,
 * {@code ?} matches exactly one, everything else is literal and case-sensitive.
 * There is no regex, no escaping, no path semantics — a richer language would be a
 * second query language nobody audits, the same reasoning that kept
 * {@link DefinitionOfDoneGrammar} to one requirement shape.
 *
 * <p>A policy that parses to the empty list means "no policy" and is stored as null,
 * which is the pre-V49 behaviour (D-85): every approval request stays with a human
 * decider behind the WIKI4AI-240 door.
 */
public final class AutoApprovalPolicyGrammar {

    /** Hard cap on the stored policy — the DB column is VARCHAR(255). */
    public static final int MAX_LENGTH = 255;

    /** The two outcomes a rule can carry. */
    public static final String ALLOW = "allow";
    public static final String DENY = "deny";

    /** One rule: {@code allow:} or {@code deny:} plus a non-blank glob. */
    private static final Pattern RULE = Pattern.compile("^(allow|deny):(.+)$");

    /** A rule as parsed: the outcome plus the glob it matches, precompiled. */
    public record Rule(String outcome, String glob, Pattern regex) {

        /** The rule as it was written — what the audit quotes back. */
        public String text() {
            return outcome + ":" + glob;
        }

        public boolean matches(String command) {
            return command != null && regex.matcher(command).matches();
        }
    }

    private AutoApprovalPolicyGrammar() {
    }

    /**
     * Parse a stored policy into its rules. A null/blank policy is the empty list:
     * the project automates nothing.
     *
     * @throws IllegalArgumentException when a token is not an {@code allow:<glob>}
     *                                  or {@code deny:<glob>} rule — mapped to 400
     *                                  at the write door (the request text is the
     *                                  problem), and treated as "no policy" rather
     *                                  than 500 if it can only come from a
     *                                  hand-written row at read time.
     */
    public static List<Rule> parse(String policy) {
        List<Rule> out = new ArrayList<>();
        if (policy == null || policy.isBlank()) {
            return out;
        }
        if (policy.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("Auto-approval policy is " + policy.length()
                    + " characters, the limit is " + MAX_LENGTH);
        }
        for (String token : policy.split(",")) {
            String t = token.trim();
            if (t.isEmpty()) {
                continue;
            }
            var m = RULE.matcher(t);
            if (!m.matches()) {
                throw new IllegalArgumentException("Unparsable auto-approval rule '" + t
                        + "'. The only supported shapes are 'allow:<glob>' and 'deny:<glob>' "
                        + "matched against the approval request's command, e.g. "
                        + "'allow:escalate sandbox*'.");
            }
            String outcome = m.group(1);
            String glob = m.group(2).trim();
            if (glob.isEmpty()) {
                throw new IllegalArgumentException("Auto-approval rule '" + t
                        + "' has an empty glob; write the command pattern after the colon, "
                        + "e.g. 'allow:escalate sandbox*'.");
            }
            out.add(new Rule(outcome, glob, globToRegex(glob)));
        }
        return out;
    }

    /** The first rule matching the command, or empty when none does. */
    public static Optional<Rule> firstMatch(List<Rule> rules, String command) {
        for (Rule rule : rules) {
            if (rule.matches(command)) {
                return Optional.of(rule);
            }
        }
        return Optional.empty();
    }

    /** The outcome a matched rule decides: the approval_outcome vocabulary of WIKI4AI-240. */
    public static String outcomeOf(Rule rule) {
        return ALLOW.equals(rule.outcome())
                ? com.wiki4ai.service.WorkItemCommentContract.APPROVAL_OUTCOME_APPROVED
                : com.wiki4ai.service.WorkItemCommentContract.APPROVAL_OUTCOME_DENIED;
    }

    /**
     * Compile the tiny glob: {@code *} is any run, {@code ?} is one character,
     * everything else is a literal. The whole command has to match, so the pattern
     * is anchored end to end — a rule without {@code *} matches only the exact text.
     */
    static Pattern globToRegex(String glob) {
        StringBuilder sb = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                sb.append(".*");
            } else if (c == '?') {
                sb.append('.');
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(sb.append('$').toString());
    }
}
