package com.wiki4ai.service;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detection of a question default that would perform a privileged action if nobody
 * answers in time (WIKI4AI-263).
 *
 * <h2>The incident this class exists for</h2>
 * On 2026-11-24 (MyHood, projekt 128) question 1290 carried the default „M1 zlúči BE !64
 * sám (fast lane)“. A question's {@code default_if_no_answer} is what an agent does when
 * the deadline passes with no human answer (WIKI4AI-246) — and this default was a
 * <b>merge</b>, on a project whose rule (D-47) required review on the strict path. The
 * default did not bypass review because an agent broke a rule; it bypassed it because the
 * default <i>was</i> the fast lane, and nothing at the moment of asking said so. The
 * question was legal, the default was legal, and the project rule was enforced only in
 * the moment the default was already executing.
 *
 * <h2>A warning at the moment of asking, never a refusal</h2>
 * This class only <b>observes</b>, exactly like {@link CommentSubstitutionWarnings} whose
 * advisory mechanism it reuses: the question is stored with its 201 whatever this finds,
 * because a default naming a merge is sometimes exactly the right default — with the
 * owner's agreement. What changes is that the author learns, in the same response, that
 * the default performs a privileged action, and the response carries the machine-readable
 * twin of the warning: {@code defaultRequiresPolicy: true} on the DTO. The remedy the
 * warning names is the project's own instrument: the escalation policy's
 * {@code auto_approval_policy} (WIKI4AI-238) is where „merge sám povolený / zakázaný“
 * belongs, so the default and the rule stop being two documents that can disagree.
 *
 * <h2>The patterns, and what each one is worth</h2>
 * Three families, matched case-insensitively on word stems over the default text:
 * <ul>
 *   <li><b>merge</b> — {@code merge}, {@code mergeRequest}, {@code zlúč/zluc/zlúči/mrg}
 *   (the Slovak stems of „zlúčiť“, the incident's own verb);</li>
 *   <li><b>deploy</b> — {@code deploy}, {@code nasad/nasadť}, {@code release},
 *   {@code publish}, {@code rollout};</li>
 *   <li><b>host change</b> — {@code reboot}, {@code restart}, {@code poweroff},
 *   {@code shutdown}, {@code ssh}, {@code sudo}, {@code systemctl}, {@code docker},
 *   {@code chmod}, {@code install} — the {@code approval_request} vocabulary of
 *   WIKI4AI-240, which is the same class of action.</li>
 * </ul>
 * A stem match, not a whole word: „zlúči“ must hit the stem „zlúč“, and „mergnem“ must
 * hit „merge“. That admits a rare false positive („released“ in prose) — and a false
 * positive here costs one advisory sentence, while a false negative is the incident
 * repeating itself. The asymmetry is why the matcher is deliberately wide.
 *
 * <h2>Stateless</h2>
 * One static method over the payload map. No database, no configuration.
 */
public final class QuestionDefaultPolicyWarnings {

    /** Machine-readable token, first word of the warning, for agents that branch on it. */
    public static final String TOKEN = "QUESTION_DEFAULT_PRIVILEGED:";

    /** The payload key whose text is scanned — the question contract's own field. */
    public static final String DEFAULT_FIELD = WorkItemCommentContract.QUESTION_DEFAULT_FIELD;

    private static final Pattern PRIVILEGED = Pattern.compile(
            "(?i)\\b(merge\\w*|mrg\\b|zl\u00fa\u010d\\w*|zluc\\w*|sluc\\w*"
                    + "|deploy\\w*|nasad\\w*|release\\w*|publish\\w*|rollout\\w*"
                    + "|reboot\\w*|restart\\w*|poweroff|shutdown\\w*|ssh\\b|sudo\\b"
                    + "|systemctl\\b|docker\\b|chmod\\b|install\\w*)");

    private static final String REMEDY =
            "A question's default is what runs when the deadline passes with no answer"
                    + " (WIKI4AI-246). If this default needs a project rule's blessing (merge"
                    + " on a review-required path, a deploy, a host change), agree it BEFORE"
                    + " the deadline: the project's auto_approval_policy (WIKI4AI-238) or an"
                    + " approval_request (WIKI4AI-240) is the place that says yes/no — not the"
                    + " default text. The question was stored exactly as sent; this is advisory.";

    private QuestionDefaultPolicyWarnings() {
    }

    /**
     * The warning for one question payload, or {@code null} when the default names no
     * privileged action (including: no default at all — a question without a default
     * cannot execute anything by itself).
     */
    public static String detect(Map<String, Object> payload) {
        if (payload == null) {
            return null;
        }
        Object raw = payload.get(DEFAULT_FIELD);
        if (!(raw instanceof String text) || text.isBlank()) {
            return null;
        }
        Matcher m = PRIVILEGED.matcher(text);
        if (!m.find()) {
            return null;
        }
        return TOKEN + " the default_if_no_answer performs a privileged action (\""
                + m.group(1) + "\") — it could bypass a project rule (review, deploy gate,"
                + " host-change approval) the moment the deadline passes. " + REMEDY;
    }
}
