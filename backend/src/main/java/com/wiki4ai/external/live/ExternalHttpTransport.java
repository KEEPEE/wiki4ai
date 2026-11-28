package com.wiki4ai.external.live;

import com.wiki4ai.exception.ExternalAdapterException;

import java.util.Map;

/**
 * WIKI4AI-231 MR2: the single injectable transport of the live adapters.
 * Production wires the JDK implementation, tests a fake — no test opens a
 * socket. 404 is {@code null}; any other failure is an
 * {@code ExternalAdapterException}, never a swallowed empty body.
 */
public interface ExternalHttpTransport {

    /** GET {@code url} with the given headers; body on 2xx, {@code null} on 404. */
    String get(String url, Map<String, String> headers);

    /**
     * WIKI4AI-231 MR3: POST a JSON body; body on 2xx (empty for a 204),
     * {@code null} on 404, {@code ExternalAdapterException} on anything else.
     * Same failure contract as {@link #get} — a write failure is never a
     * swallowed empty result. Default: a read-only transport refuses a write
     * explicitly; it never pretends the write happened.
     */
    default String post(String url, Map<String, String> headers, String jsonBody) {
        throw new ExternalAdapterException("this transport does not support writes (POST)");
    }

    /** WIKI4AI-231 MR3: PUT a JSON body; same contract as {@link #post}. */
    default String put(String url, Map<String, String> headers, String jsonBody) {
        throw new ExternalAdapterException("this transport does not support writes (PUT)");
    }
}
