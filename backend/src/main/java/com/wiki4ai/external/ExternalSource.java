package com.wiki4ai.external;

/**
 * WIKI4AI-231 (MR 1): the kind of tracker a work item can be bound to.
 *
 * <p>The key is the stable wire token. It is not an external identity — the
 * single identity of an external issue stays the globally unique
 * {@code externalRef} on the work item (V20); this enum only says which
 * adapter can speak that ref. {@link #fromKey(String)} returns {@code null}
 * for an unknown key instead of throwing — the {@code roleForAlias}
 * convention: the caller must see the rejection; a silent fallback to a
 * default tracker would bind an item to the wrong system.
 */
public enum ExternalSource {

    JIRA("jira"),
    GITHUB("github");

    private final String key;

    ExternalSource(String key) {
        this.key = key;
    }

    /** Stable lowercase token; never derived from {@code name()}. */
    public String key() {
        return key;
    }

    /** Case-insensitive; {@code null} for null, blank or unknown keys. */
    public static ExternalSource fromKey(String key) {
        if (key == null) {
            return null;
        }
        String trimmed = key.trim();
        for (ExternalSource source : values()) {
            if (source.key.equalsIgnoreCase(trimmed)) {
                return source;
            }
        }
        return null;
    }
}
