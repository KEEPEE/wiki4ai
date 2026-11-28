package com.wiki4ai.external;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * WIKI4AI-231 (MR 1): the per-project status mapping the card asks for
 * ("mapovanie stavov konfigurovateľné per projekt", e.g. running →
 * Rozpracované, done → Hotovo).
 *
 * <p>Model only in this MR: an immutable wiki-state → external-status-string
 * table; where it is stored per project is MR 2's question. Both directions
 * answer {@code null} for a miss rather than throwing — a miss is normal for
 * a partially configured project, and the caller
 * ({@link ExternalIssueAdapter#compareStatus}) turns it into an explicit
 * outcome, never into a silent "in sync".
 */
public final class ExternalStatusMapping {

    private final Map<String, String> wikiToExternal;

    private ExternalStatusMapping(Map<String, String> wikiToExternal) {
        this.wikiToExternal = Map.copyOf(wikiToExternal);
    }

    /** Wiki state → tracker status string; blank keys or values are rejected —
     *  an empty status string is how a mapping bug looks, not a mapping. */
    public static ExternalStatusMapping of(Map<String, String> wikiToExternal) {
        Map<String, String> normalized = new LinkedHashMap<>();
        wikiToExternal.forEach((wiki, external) -> {
            if (wiki == null || wiki.isBlank() || external == null || external.isBlank()) {
                throw new IllegalArgumentException(
                        "status mapping entries need a non-blank wiki state and external status");
            }
            normalized.put(wiki.trim().toLowerCase(Locale.ROOT), external.trim());
        });
        return new ExternalStatusMapping(normalized);
    }

    /** The tracker's status string for a wiki state, or {@code null} when unmapped. */
    public String externalFor(String wikiStatus) {
        if (wikiStatus == null) {
            return null;
        }
        return wikiToExternal.get(wikiStatus.trim().toLowerCase(Locale.ROOT));
    }

    /** The wiki state a tracker status string stands for, or {@code null} when unmapped. */
    public String wikiFor(String externalStatus) {
        if (externalStatus == null) {
            return null;
        }
        String wanted = externalStatus.trim();
        for (Map.Entry<String, String> entry : wikiToExternal.entrySet()) {
            if (entry.getValue().equalsIgnoreCase(wanted)) {
                return entry.getKey();
            }
        }
        return null;
    }
}
