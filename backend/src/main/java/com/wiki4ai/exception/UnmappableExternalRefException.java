package com.wiki4ai.exception;

/**
 * WIKI4AI-231 (MR 1): the {@code externalRef} string cannot be addressed by
 * this adapter — wrong syntax for the tracker, blank, or longer than the
 * {@code external_ref} column allows.
 *
 * <p>Explicit by contract: returning "nothing found" here would let a typo'd
 * reference look like a successfully skipped item — the silent loss the card
 * forbids.
 */
public class UnmappableExternalRefException extends ExternalAdapterException {

    public UnmappableExternalRefException(String externalRef, String sourceKey, String why) {
        super("external reference '" + externalRef + "' is not addressable by the "
                + sourceKey + " adapter: " + why);
    }
}
