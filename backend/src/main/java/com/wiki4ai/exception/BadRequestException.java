package com.wiki4ai.exception;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Exception for invalid client requests detected in the service layer
 * (e.g., missing or blank required fields). Mapped to HTTP 400 Bad Request
 * by GlobalExceptionHandler.
 * <p>
 * <b>WIKI4AI-248:</b> a throw site may say <i>which field of the request</i> its
 * message is about, next to the message. The message itself is unchanged — same
 * string, same wording — and the field is carried beside it, so every caller that
 * reads {@code message} today keeps working. {@code GlobalExceptionHandler} is the
 * one place that turns this into the {@code fieldErrors} array of the 400 body; no
 * controller builds that array itself.
 * <p>
 * Why the field is declared here rather than guessed from the message: the message
 * is prose written for a human ("Work item title is required"), and prose does not
 * reliably name the JSON key the client sent — "Actor id is required" names
 * {@code actorId}. The class that checks the value is the only one that knows both,
 * so it says both. The handler still has a fallback for the throw sites that do not
 * declare a field; see {@code GlobalExceptionHandler#deriveFieldErrors}.
 */
public class BadRequestException extends RuntimeException {

    /**
     * Field of the request → what is wrong with it, in the order the client should
     * read it. Empty when the throw site did not name a field; the handler then
     * derives what it can from the message.
     */
    private final Map<String, String> fieldErrors;

    public BadRequestException(String message) {
        this(message, (Map<String, String>) null);
    }

    /**
     * A 400 about exactly one field of the request. {@code field} is the name as the
     * client sent it ({@code projectId}, {@code body}, {@code kind}, {@code handle}),
     * never the name of an entity column or of a Java field of an entity.
     */
    public BadRequestException(String message, String field) {
        this(message, field == null ? null : Map.of(field, message == null ? "" : message));
    }

    /**
     * A 400 about several fields, or about one field whose message is not that
     * field's own sentence (a joined list of payload violations, for example). The
     * iteration order of the map is the order the client is told.
     */
    public BadRequestException(String message, Map<String, String> fieldErrors) {
        super(message);
        this.fieldErrors = fieldErrors == null || fieldErrors.isEmpty()
                ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(fieldErrors));
    }

    /** Never {@code null}; empty when no field was declared. */
    public Map<String, String> getFieldErrors() {
        return fieldErrors;
    }
}
