package com.wiki4ai.exception;

/**
 * WIKI4AI-231 (MR 1): base of the external-adapter failure family. Nothing
 * maps these to HTTP in this MR — no controller throws them yet; MR 2's sync
 * engine decides how they surface on the wire.
 */
public class ExternalAdapterException extends RuntimeException {

    public ExternalAdapterException(String message) {
        super(message);
    }
}
