package com.wiki4ai.util;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The grammar of a project's definition of done (WIKI4AI-236 vrstva 2).
 *
 * <p>A definition is a comma-separated list of requirements. The only requirement
 * shape the grammar accepts is {@code result:<payloadKey>} — "a comment of kind
 * {@code result} whose payload carries a non-empty value under {@code payloadKey}".
 * The card's example, "done len s result komentárom typu tested s odkazom na test
 * na dev", is written {@code result:tested}: the result comment's payload then has
 * to carry a non-blank {@code tested} holding the link.
 *
 * <p>Deliberately tiny. A richer language (per-kind rules, boolean operators,
 * required kinds beyond {@code result}) would be a second query language nobody
 * audits; the card asked for one rule shape and this is it. A definition that
 * parses to the empty list means "no definition" and is stored as null, which is
 * the pre-236 behaviour (D-85).
 */
public final class DefinitionOfDoneGrammar {

    /** One requirement: {@code result:} plus a lowercase payload key. */
    private static final Pattern REQUIREMENT = Pattern.compile("^result:([a-z][a-z0-9_]*)$");

    /** Hard cap on the stored definition — the DB column is VARCHAR(255). */
    public static final int MAX_LENGTH = 255;

    private DefinitionOfDoneGrammar() {
    }

    /**
     * Parse a stored definition into its requirements. A null/blank definition is
     * the empty list: the project defines nothing.
     *
     * @throws IllegalArgumentException when a token is not a {@code result:<key>}
     *                                  requirement — mapped to 400 at the write
     *                                  door (the request text is the problem), and
     *                                  it can only come from a hand-written row
     *                                  at read time, where the caller treats it as
     *                                  "no definition" rather than 500.
     */
    public static List<String> parse(String definition) {
        List<String> out = new ArrayList<>();
        if (definition == null || definition.isBlank()) {
            return out;
        }
        if (definition.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("Definition of done is " + definition.length()
                    + " characters, the limit is " + MAX_LENGTH);
        }
        for (String token : definition.split(",")) {
            String t = token.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (!REQUIREMENT.matcher(t).matches()) {
                throw new IllegalArgumentException("Unparsable definition-of-done requirement '" + t
                        + "'. The only supported shape is 'result:<payloadKey>', e.g. 'result:tested' "
                        + "(a 'result' comment whose payload carries a non-empty 'tested').");
            }
            if (!out.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    /** The payload key a {@code result:<key>} requirement names. */
    public static String payloadKey(String requirement) {
        return requirement.substring("result:".length());
    }
}
