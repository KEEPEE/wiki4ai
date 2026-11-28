package com.wiki4ai.external.live;

import com.wiki4ai.exception.ExternalAdapterException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * WIKI4AI-231 MR2: the fake transport behind every live-adapter test. It
 * answers from canned bodies only and refuses any URL it was not seeded with —
 * a test that grew a real network dependency would fail here, not reach a
 * tracker. Every call is recorded so tests can assert what was sent (and that
 * no secret rode along in a URL or a message).
 */
public final class FakeExternalHttpTransport implements ExternalHttpTransport {

    public record Call(String method, String url, Map<String, String> headers, String body) {
    }

    private final Map<String, String> bodies = new LinkedHashMap<>();
    private final Map<String, Integer> errorCodes = new LinkedHashMap<>();
    private final List<Call> calls = new ArrayList<>();

    /** Seed a 2xx body, or {@code null} for "the tracker answered 404". */
    public FakeExternalHttpTransport respond(String url, String body) {
        bodies.put(url, body);
        return this;
    }

    /** Seed a non-2xx answer for any verb: the transport throws like the JDK one does. */
    public FakeExternalHttpTransport failWith(String url, int statusCode) {
        errorCodes.put("* " + url, statusCode);
        return this;
    }

    /** WIKI4AI-231 MR3: seed a non-2xx answer for one verb only. */
    public FakeExternalHttpTransport failWith(String method, String url, int statusCode) {
        errorCodes.put(method + " " + url, statusCode);
        return this;
    }

    @Override
    public String get(String url, Map<String, String> headers) {
        return exchange("GET", url, headers, null);
    }

    @Override
    public String post(String url, Map<String, String> headers, String jsonBody) {
        return exchange("POST", url, headers, jsonBody);
    }

    @Override
    public String put(String url, Map<String, String> headers, String jsonBody) {
        return exchange("PUT", url, headers, jsonBody);
    }

    private String exchange(String method, String url, Map<String, String> headers, String body) {
        calls.add(new Call(method, url, Map.copyOf(headers), body));
        Integer failure = errorCodes.get(method + " " + url);
        if (failure == null) {
            failure = errorCodes.get("* " + url);
        }
        if (failure != null) {
            throw new ExternalAdapterException("the tracker answered HTTP " + failure);
        }
        if (!bodies.containsKey(url)) {
            throw new AssertionError("no canned answer for " + method + " " + url
                    + " — tests must not reach a real tracker");
        }
        return bodies.get(url);
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    /** WIKI4AI-231 MR3: only the write calls — what a sync run actually changed. */
    public List<Call> writeCalls() {
        return calls.stream().filter(call -> !"GET".equals(call.method())).toList();
    }
}
