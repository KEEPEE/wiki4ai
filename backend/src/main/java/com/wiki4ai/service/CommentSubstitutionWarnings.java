package com.wiki4ai.service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detection of traces left by a failed shell command substitution in a comment body
 * (WIKI4AI-243).
 *
 * <h2>The incident this class exists for</h2>
 * Agents write comments through {@code python3 -c "..."} or {@code curl} with the text
 * inside double quotes. The shell then processes backticks inside those quotes as a
 * command substitution: {@code `git status`} is executed, its output (usually empty or
 * an error) replaces it, and the comment is stored with the code names silently gone.
 * Two agents lost the identifiers in their own text this way in one evening (MyHood
 * work item 54, comments #526 and #548) and had to post a second, corrected comment —
 * which the API, by design, cannot replace the first one with.
 *
 * <h2>A warning, never a refusal</h2>
 * This class only <b>observes</b>. The comment is written exactly as it arrived, with
 * its 201, whatever this finds — refusing a body because a heuristic suspects the
 * shell mangled it would reject legitimate text (aligned tables, prose with double
 * spaces) and would change the behavior of an endpoint that today accepts it. The
 * warnings ride along in the POST response as an added {@code warnings} field, and the
 * message names the fix: write the body from a file ({@code --body-file} in the CLI
 * and the MCP tool, {@code --data @file} with curl) or use a heredoc with a quoted
 * delimiter ({@code << 'EOF'}), so the shell never sees the content at all.
 *
 * <h2>The traces, and what each one is worth</h2>
 * <ul>
 *   <li><b>Two or more consecutive spaces between words.</b> The dominant trace: the
 *   substitution consumed {@code `code`} and left the spaces that surrounded it. This
 *   is the card's own example ("—  pri"). Outside fenced code blocks and inline code,
 *   where runs of spaces are legitimate formatting.</li>
 *   <li><b>An empty inline-code span</b> — two adjacent backticks, or a backtick pair
 *   holding only whitespace. A pair with nothing between them is what a half-escaped
 *   substitution leaves behind.</li>
 * </ul>
 * Both are heuristics and both are allowed to be wrong; that is exactly why their
 * output is advisory. A body with no trace produces no warnings and the response is
 * byte-for-byte what it was before this class existed (the DTO omits null fields).
 *
 * <h2>Stateless</h2>
 * One static method over the body text. No database, no configuration, no thresholds
 * to tune: the rules are the two bullets above.
 */
public final class CommentSubstitutionWarnings {

    /** Upper bound on reported warnings; a body can be mangled in many places. */
    private static final int MAX_WARNINGS = 3;

    /** How many characters of context around a trace are quoted back to the author. */
    private static final int SNIPPET_CONTEXT = 24;

    /** One inline-code span on one line: backtick to the next backtick. */
    private static final Pattern INLINE_CODE = Pattern.compile("`[^`]*`");

    private static final String REMEDY =
            "This often means the shell consumed a `...` command substitution from the text"
                    + " before it reached the API. Send the body from a file instead: --body-file"
                    + " (wiki4ai_cli.py and the MCP workitem_comment tool) or curl --data @file,"
                    + " or a heredoc with a QUOTED delimiter: << 'EOF'. The comment was still"
                    + " stored exactly as sent.";

    private CommentSubstitutionWarnings() {
    }

    /**
     * The warnings for one comment body, in order of appearance, at most
     * {@value #MAX_WARNINGS}.
     *
     * @param body the trimmed body as it will be stored; null is treated as clean
     * @return an empty list when nothing looks like a substitution trace
     */
    public static List<String> detect(String body) {
        List<String> warnings = new ArrayList<>();
        if (body == null || body.isEmpty()) {
            return warnings;
        }

        String[] lines = body.split("\n", -1);
        boolean insideFence = false;
        int lineNo = 0;
        for (String line : lines) {
            lineNo++;
            String trimmed = line.stripLeading();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                insideFence = !insideFence;
                continue;
            }
            if (insideFence) {
                continue;
            }
            // Four-space indentation is a code block in Markdown; runs of spaces
            // inside it are formatting, not a trace.
            if (line.startsWith("    ")) {
                continue;
            }
            scanLine(line, lineNo, warnings);
            if (warnings.size() >= MAX_WARNINGS) {
                break;
            }
        }
        return warnings;
    }

    /** The two traces of one non-code line. */
    private static void scanLine(String line, int lineNo, List<String> warnings) {
        String outsideCode = stripInlineCode(line);

        // Trace 1: a run of two or more spaces between non-space characters.
        int reported = 0;
        int from = 0;
        while (warnings.size() < MAX_WARNINGS) {
            int idx = findSpaceRun(outsideCode, from);
            if (idx < 0) {
                break;
            }
            warnings.add("Line " + lineNo + ": double space where text was removed ("
                    + snippet(outsideCode, idx) + "). " + REMEDY);
            reported++;
            from = idx + 2;
        }
        if (reported > 0) {
            return; // one trace per line is enough to make the point
        }

        // Trace 2: an empty inline-code span — `` or ` `.
        int empty = findEmptyBacktickPair(line);
        if (empty >= 0 && warnings.size() < MAX_WARNINGS) {
            warnings.add("Line " + lineNo + ": empty inline-code span (" + snippet(line, empty)
                    + "). " + REMEDY);
        }
    }

    /**
     * Index of the first run of two or more spaces that sits between non-space
     * characters, or -1. Leading and trailing runs are excluded: indentation and
     * line endings are not traces.
     */
    private static int findSpaceRun(String line, int from) {
        for (int i = Math.max(from, 1); i + 2 < line.length(); i++) {
            if (line.charAt(i) == ' ' && line.charAt(i + 1) == ' '
                    && line.charAt(i - 1) != ' ' && isWordChar(line.charAt(i - 1))
                    && isWordChar(line.charAt(i + 2))) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isWordChar(char c) {
        return !Character.isWhitespace(c);
    }

    /** Index of the first empty backtick pair (`` or a pair holding only spaces), or -1. */
    private static int findEmptyBacktickPair(String line) {
        for (int i = line.indexOf('`'); i >= 0 && i + 1 < line.length(); i = line.indexOf('`', i + 1)) {
            int j = line.indexOf('`', i + 1);
            if (j < 0) {
                return -1;
            }
            if (line.substring(i + 1, j).isBlank()) {
                return i;
            }
            i = j;
        }
        return -1;
    }

    /**
     * The line with inline-code spans replaced by a placeholder, so a double space
     * <i>around or inside</i> {@code `some code`} is not reported: when the backticks
     * are still there, nothing was substituted away — the text survived the shell. The
     * space runs touching a placeholder collapse to one space for the same reason.
     * Backtick pairing is naive (first {@code `} to next {@code `}); good enough for a
     * warning.
     */
    private static String stripInlineCode(String line) {
        Matcher m = INLINE_CODE.matcher(line);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find()) {
            out.append(line, last, m.start());
            out.append('\u0001');
            last = m.end();
        }
        out.append(line, last, line.length());
        return out.toString().replaceAll(" +\u0001", " \u0001").replaceAll("\u0001 +", "\u0001 ");
    }

    /** A short quoted excerpt around index {@code at}, for the warning message. */
    private static String snippet(String line, int at) {
        int from = Math.max(0, at - SNIPPET_CONTEXT);
        int to = Math.min(line.length(), at + SNIPPET_CONTEXT);
        String text = line.substring(from, to).replace("\n", " ");
        return "\"" + (from > 0 ? "…" : "") + text + (to < line.length() ? "…" : "") + "\"";
    }
}
