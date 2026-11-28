package com.wiki4ai.exception;

/**
 * WIKI4AI-231 (MR 1): the reference parsed fine, but the tracker has no such
 * issue — the binding points at something that does not exist (anymore).
 *
 * <p>Distinct from {@link UnmappableExternalRefException}: one is "we cannot
 * even speak this reference", the other is "we asked, the tracker answered
 * no". Neither is a silent skip.
 */
public class ExternalIssueNotFoundException extends ExternalAdapterException {

    public ExternalIssueNotFoundException(String formattedRef, String sourceKey) {
        super("no " + sourceKey + " issue found for external reference '" + formattedRef + "'");
    }
}
