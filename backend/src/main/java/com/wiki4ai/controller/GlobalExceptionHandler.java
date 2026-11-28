package com.wiki4ai.controller;

import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.exception.CapacityConflictException;
import com.wiki4ai.exception.CommentContractException;
import com.wiki4ai.exception.ContentEditException;
import com.wiki4ai.exception.DefinitionOfDoneException;
import com.wiki4ai.exception.DocumentVersionConflictException;
import com.wiki4ai.exception.ExternalAdapterException;
import com.wiki4ai.exception.ExternalIssueNotFoundException;
import com.wiki4ai.exception.RateLimitExceededException;
import com.wiki4ai.exception.RegistrationDisabledException;
import com.wiki4ai.exception.SecretsRejectedException;
import com.wiki4ai.exception.SetupAlreadyCompletedException;
import com.wiki4ai.exception.UnmappableExternalRefException;
import com.wiki4ai.exception.VaultScopeRequiredException;
import com.wiki4ai.exception.VaultV2ConflictException;
import com.wiki4ai.model.Document;
import com.wiki4ai.repository.DocumentRepository;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.OptimisticLockException;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.StaleObjectStateException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Global exception handler for REST controllers.
 * Provides consistent error responses across all API endpoints.
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * WIKI4AI-72: used to resolve the document's current version after a JPA
     * optimistic-locking failure, so the 409 body can carry it. Injected with
     * {@code required = false} because @WebMvcTest slices that load this advice
     * do not create repository beans; when absent the 409 body simply omits
     * currentVersion (the client still re-reads and retries).
     */
    @Autowired(required = false)
    private DocumentRepository documentRepository;

    // ── WIKI4AI-248: every 400 names the field it is about ──────────────────────

    /**
     * WIKI4AI-248: the key every 400 body carries beside {@code message} — an array of
     * {@code {"field": "...", "message": "..."}} objects, one per field the client has
     * to change.
     * <p>
     * <b>Additive, and that is the whole design.</b> {@code error}, {@code message},
     * {@code status} and {@code timestamp} keep their exact previous values wherever
     * they had one; a consumer that reads only {@code message} sees the same sentence it
     * saw before. The one thing that stops being possible is an empty {@code message}:
     * where a handler had nothing to say (bean validation answered
     * {@code POST /api/v1/actors} with an {@code errors} map and no {@code message} at
     * all), the summary of {@code fieldErrors} is written into it.
     * <p>
     * It lives here, in the one {@code @RestControllerAdvice}, and not in the
     * controllers: the array is built by {@link #fieldErrorsArray} from whatever the
     * handler knows, so a new endpoint gets it for free instead of copying a builder.
     */
    static final String FIELD_ERRORS_KEY = "fieldErrors";

    /**
     * Field names a message states in one of the shapes this codebase writes. The
     * shapes are listed rather than inferred from prose because prose lies about the
     * JSON key: "Actor id is required" would hand a client a field called {@code id}.
     * A throw site that knows its field declares it on the exception
     * ({@link BadRequestException}); this is the fallback for the ones that do not, and
     * it only ever reads a name the message itself quotes or names as the subject.
     */
    private static final List<Pattern> FIELD_PATTERNS = List.of(
            // "Parameter 'x' …" / "Field 'x' …" name the key outright, whatever the rest of
            // the sentence says ("… is required", "… must be a number").
            Pattern.compile("^Parameter '([A-Za-z_][A-Za-z0-9_.-]*)'"),
            Pattern.compile("^Field '([A-Za-z_][A-Za-z0-9_.-]*)'"),
            Pattern.compile("^Invalid value for (?:parameter|field) '([A-Za-z_][A-Za-z0-9_.-]*)'"),
            Pattern.compile("^Unknown ([A-Za-z_][A-Za-z0-9_-]*) '[^']*"),
            Pattern.compile("^Invalid ([A-Za-z_][A-Za-z0-9_-]*) '[^']*"),
            Pattern.compile("^'([A-Za-z_][A-Za-z0-9_.-]*)' is required"));

    /** {@code Invalid payload field: 'x' must be …; 'y' must be …} — one entry per key. */
    private static final Pattern PAYLOAD_FIELD = Pattern.compile("'([A-Za-z_][A-Za-z0-9_.-]*)'");

    /**
     * Field name used when a 400 cannot be attributed to any field of the request.
     * Honest over precise: the message still says what is wrong, but the handler will
     * not invent a key the client never sent.
     */
    private static final String WHOLE_REQUEST_FIELD = "request";

    /**
     * The {@code fieldErrors} array for a field → message map, in the map's order.
     * Every entry has both keys, so a consumer can iterate without branching.
     */
    private static List<Map<String, Object>> fieldErrorsArray(Map<String, String> fields) {
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Map.Entry<String, String> field : fields.entrySet()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("field", field.getKey());
            // An entry with an empty message is the bug this card is about, so it is
            // not allowed to reappear one level down: the entry says its own field.
            entry.put("message", field.getValue() != null && !field.getValue().isBlank()
                    ? field.getValue()
                    : "Invalid value for field '" + field.getKey() + "'");
            entries.add(entry);
        }
        return entries;
    }

    /**
     * One sentence out of the field entries — used only where the handler had no
     * {@code message} of its own, so an existing message is never rewritten.
     * <p>
     * One entry repeats its own message ("Actor handle is required"), which is what a
     * client of the old body would have wanted to read; several are joined, prefixed
     * once. With nothing to summarize the sentence is still non-empty, because the
     * point of this half of the card is that {@code message} stops being blank.
     */
    private static String summarizeFieldErrors(Map<String, String> fields) {
        if (fields == null || fields.isEmpty()) {
            return "Invalid request";
        }
        if (fields.size() == 1) {
            Map.Entry<String, String> only = fields.entrySet().iterator().next();
            String message = only.getValue();
            return message != null && !message.isBlank()
                    ? message
                    : "Invalid value for field '" + only.getKey() + "'";
        }
        return "Invalid request: " + fields.values().stream()
                .map(message -> message != null ? message : "")
                .collect(Collectors.joining("; "));
    }

    /**
     * A one-entry field map for a handler that knows the field but has no map to
     * carry. Keeps every 400 body built the same way.
     */
    private static Map<String, String> singleField(String field, String message) {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put(field != null ? field : WHOLE_REQUEST_FIELD, message != null ? message : "");
        return fields;
    }

    /**
     * Best-effort attribution of a message that carries no structured field: read the
     * field name out of the message when it states one in a shape this codebase
     * produces, otherwise say the request as a whole. The map is empty only when the
     * message is empty too — there is then nothing to attribute, and the handler still
     * writes a non-empty {@code message} out of the summary.
     */
    private static Map<String, String> deriveFieldErrors(String message) {
        Map<String, String> fields = new LinkedHashMap<>();
        if (message == null || message.isBlank()) {
            return fields;
        }
        String text = message.trim();

        if (text.startsWith("Invalid payload field: ")) {
            Matcher keys = PAYLOAD_FIELD.matcher(text);
            while (keys.find()) {
                fields.put(keys.group(1), text);
            }
            if (!fields.isEmpty()) {
                return fields;
            }
        }
        for (Pattern pattern : FIELD_PATTERNS) {
            Matcher matcher = pattern.matcher(text);
            if (matcher.find()) {
                fields.put(matcher.group(1), text);
                return fields;
            }
        }
        fields.put(WHOLE_REQUEST_FIELD, text);
        return fields;
    }

    /**
     * The {@code message} of a 400 body: what the handler said, or — when it said
     * nothing — the summary of the field entries. WIKI4AI-248: this is the line that
     * makes an empty {@code message} impossible.
     */
    private static String nonBlankMessage(String stated, Map<String, String> fields) {
        return stated != null && !stated.isBlank() ? stated : summarizeFieldErrors(fields);
    }

    /**
     * Handle validation errors from @Valid annotated request bodies.
     * Returns 400 Bad Request with field-level error details.
     */
    /**
     * WIKI4AI-231 MR 2: the external-adapter failure family on the wire. MR 1
     * left the mapping open ("MR 2's sync engine decides how they surface");
     * this is that decision: an unaddressable ref is the caller's 400, a
     * missing tracker issue is 404, an unconfigured or unreachable tracker is
     * 503 — never a 200 with an empty body, which is the silent skip the card
     * forbids. Messages are the exception's own; they carry no credential.
     */
    @ExceptionHandler(UnmappableExternalRefException.class)
    public ResponseEntity<Map<String, Object>> handleUnmappableExternalRef(
            UnmappableExternalRefException ex) {
        return adapterFailure(HttpStatus.BAD_REQUEST, ex);
    }

    @ExceptionHandler(ExternalIssueNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleExternalIssueNotFound(
            ExternalIssueNotFoundException ex) {
        return adapterFailure(HttpStatus.NOT_FOUND, ex);
    }

    @ExceptionHandler(ExternalAdapterException.class)
    public ResponseEntity<Map<String, Object>> handleExternalAdapter(ExternalAdapterException ex) {
        return adapterFailure(HttpStatus.SERVICE_UNAVAILABLE, ex);
    }

    private ResponseEntity<Map<String, Object>> adapterFailure(HttpStatus status, RuntimeException ex) {
        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", status.value());
        body.put("error", status.getReasonPhrase());
        body.put("message", ex.getMessage());
        return ResponseEntity.status(status).body(body);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleValidationExceptions(
            MethodArgumentNotValidException ex) {

        // LinkedHashMap, not toMap()'s HashMap: the map's content is exactly what it
        // was, but the order the client is told in is now the order the fields were
        // declared in, which is what fieldErrors below is built from.
        Map<String, String> errors = ex.getBindingResult().getFieldErrors().stream()
                .collect(Collectors.toMap(
                        fieldError -> fieldError.getField(),
                        fieldError -> fieldError.getDefaultMessage() != null ? fieldError.getDefaultMessage() : "Invalid value",
                        (existing, replacement) -> existing,
                        LinkedHashMap::new
                ));

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "Bad Request");
        body.put("errors", errors);
        // WIKI4AI-248: 'errors' stays — it is the map consumers already read. What is
        // new is the same information as an array of {field, message} objects, and a
        // 'message' for the body that used to have none.
        body.put(FIELD_ERRORS_KEY, fieldErrorsArray(errors));
        body.put("message", summarizeFieldErrors(errors));

        return ResponseEntity.badRequest().body(body);
    }

    /**
     * Handle entity not found exceptions.
     * Returns 404 Not Found with a descriptive message.
     */
    @ExceptionHandler(EntityNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleEntityNotFound(
            EntityNotFoundException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.NOT_FOUND.value());
        body.put("error", "Not Found");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }

    /**
     * Handle access denied exceptions from RBAC permission checks.
     * Returns 403 Forbidden with a descriptive message about the missing permission.
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleAccessDenied(
            AccessDeniedException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.FORBIDDEN.value());
        body.put("error", "Forbidden");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
    }

    /**
     * WIKI4AI-264: an API token reached a vault entry its grants do not cover. Same 403
     * as the filter-chain refusal of the same rule, and the same machine-readable
     * {@code code} — an MCP client or CLI must be able to match one code for both halves
     * of the vault rule instead of parsing prose. The message repeats the code as a
     * leading token, the convention every other machine-readable refusal in this API uses
     * ({@code RESULT_COMMENT_REQUIRED}, {@code DEPENDENCY_BLOCKED}).
     */
    @ExceptionHandler(VaultScopeRequiredException.class)
    public ResponseEntity<Map<String, Object>> handleVaultScopeRequired(
            VaultScopeRequiredException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.FORBIDDEN.value());
        body.put("error", "Forbidden");
        body.put("code", VaultScopeRequiredException.CODE);
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
    }

    /**
     * WIKI4AI-70: handle closed self-registration. Returns 403 Forbidden with a
     * generic message — no details about instance state or configuration.
     */
    @ExceptionHandler(RegistrationDisabledException.class)
    public ResponseEntity<Map<String, Object>> handleRegistrationDisabled(
            RegistrationDisabledException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.FORBIDDEN.value());
        body.put("error", "Forbidden");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
    }

    /**
     * WIKI4AI-69: handle first-run setup called after the instance is already
     * initialized. Returns 403 Forbidden with a generic message — no details
     * about existing accounts are leaked.
     */
    @ExceptionHandler(SetupAlreadyCompletedException.class)
    public ResponseEntity<Map<String, Object>> handleSetupAlreadyCompleted(
            SetupAlreadyCompletedException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.FORBIDDEN.value());
        body.put("error", "Forbidden");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(body);
    }

    /**
     * WIKI4AI-70: handle unsupported HTTP methods on mapped endpoints (e.g.
     * GET /api/v1/auth/register, which only accepts POST). Returns 405 Method
     * Not Allowed instead of falling through to the generic 500 handler. The
     * Allow header lists the methods the endpoint actually supports.
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.METHOD_NOT_ALLOWED.value());
        body.put("error", "Method Not Allowed");
        if (ex.getSupportedMethods() != null) {
            body.put("allow", String.join(", ", ex.getSupportedMethods()));
        }

        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header("Allow",
                ex.getSupportedMethods() != null ? String.join(", ", ex.getSupportedMethods()) : "")
                .body(body);
    }

    /**
     * WIKI4AI-96: handle malformed request parameter values (e.g. a date query
     * parameter that is not ISO-formatted). Returns 400 Bad Request instead of
     * falling through to the generic 500 handler.
     * <p>
     * WIKI4AI-248: the parameter the client typed is also stated as a field entry —
     * {@link org.springframework.web.method.annotation.MethodArgumentTypeMismatchException#getName()}
     * is the parameter of the request, which is the name the client used.
     */
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleTypeMismatch(
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException ex) {

        String message = "Invalid value for parameter '" + ex.getName() + "'";
        Map<String, String> fields = singleField(ex.getName(), message);

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "Bad Request");
        body.put("message", message);
        body.put(FIELD_ERRORS_KEY, fieldErrorsArray(fields));

        return ResponseEntity.badRequest().body(body);
    }

    /**
     * Handle content-edit failures (find not found, ambiguous find without
     * replaceAll). Returns 400 Bad Request with the edit index and the number
     * of occurrences so clients can recover without guessing.
     * <p>
     * WIKI4AI-248: the field is {@code edits} — the request key the failing entry
     * lives in, which is the thing the caller has to change.
     */
    @ExceptionHandler(ContentEditException.class)
    public ResponseEntity<Map<String, Object>> handleContentEditException(
            ContentEditException ex) {

        Map<String, String> fields = singleField("edits", ex.getMessage());

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "Bad Request");
        body.put("message", nonBlankMessage(ex.getMessage(), fields));
        body.put("editIndex", ex.getEditIndex());
        body.put("occurrences", ex.getOccurrences());
        body.put(FIELD_ERRORS_KEY, fieldErrorsArray(fields));

        return ResponseEntity.badRequest().body(body);
    }

    /**
     * WIKI4AI-72: handle an explicit expectedVersion mismatch (the caller told us
     * which version it based its change on, and that version is stale). Returns
     * 409 Conflict with both versions so the client can re-read and retry.
     */
    @ExceptionHandler(DocumentVersionConflictException.class)
    public ResponseEntity<Map<String, Object>> handleDocumentVersionConflict(
            DocumentVersionConflictException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "Document version conflict");
        body.put("message", ex.getMessage());
        body.put("currentVersion", ex.getCurrentVersion());
        body.put("expectedVersion", ex.getExpectedVersion());

        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * WIKI4AI-72: handle JPA optimistic-locking failures — a concurrent writer
     * committed while this transaction held a stale state (the @Version safety
     * net for clients that do not send expectedVersion). Returns the same 409
     * shape as an explicit conflict, without expectedVersion: the client should
     * re-read the document and retry its change. currentVersion is resolved from
     * the database when the affected document can be identified.
     */
    @ExceptionHandler({OptimisticLockException.class, ObjectOptimisticLockingFailureException.class})
    public ResponseEntity<Map<String, Object>> handleOptimisticLockingFailure(
            RuntimeException ex) {

        Long currentVersion = resolveCurrentDocumentVersion(ex);

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "Document version conflict");
        body.put("message", "Document was modified by another writer since your last read. "
                + "Re-read the document and retry your change.");
        if (currentVersion != null) {
            body.put("currentVersion", currentVersion);
        }

        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * WIKI4AI-72: best-effort resolution of the document's current version after a
     * JPA optimistic-locking failure. Walks the cause chain for an exception that
     * carries the affected entity id (ObjectOptimisticLockingFailureException or
     * Hibernate StaleObjectStateException), then reads the fresh version from the
     * database. Returns null when the document cannot be identified — the 409 body
     * still instructs the client to re-read and retry, so a missing currentVersion
     * never hides the conflict.
     */
    private Long resolveCurrentDocumentVersion(Throwable ex) {
        if (documentRepository == null) {
            return null;
        }
        Throwable t = ex;
        while (t != null) {
            Long id = null;
            String entityName = null;
            if (t instanceof ObjectOptimisticLockingFailureException oolfe) {
                id = asLong(oolfe.getIdentifier());
                entityName = oolfe.getPersistentClassName();
            } else if (t instanceof StaleObjectStateException soe) {
                id = asLong(soe.getIdentifier());
                entityName = soe.getEntityName();
            }
            if (id != null && (entityName == null || entityName.endsWith("Document"))) {
                try {
                    return documentRepository.findById(id)
                            .map(Document::getVersion)
                            .orElse(null);
                } catch (Exception lookupError) {
                    log.debug("Could not resolve current version for conflicted document {}: {}",
                            id, lookupError.getMessage());
                    return null;
                }
            }
            t = t.getCause();
        }
        return null;
    }

    private static Long asLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(value.toString());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * Handle service-layer bad request exceptions (e.g., no field provided in an
     * update payload, blank title). Returns 400 Bad Request with the message.
     * <p>
     * WIKI4AI-248: the body also carries {@code fieldErrors}. The field comes from the
     * exception when the throw site declared one, and from the message otherwise; the
     * {@code message} itself is written exactly as the service said it, with one
     * exception — when the service said nothing, the summary of the field entries is
     * written instead, because a 400 with an empty {@code message} tells the client
     * nothing to fix.
     */
    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(
            BadRequestException ex) {

        Map<String, String> fields = ex.getFieldErrors().isEmpty()
                ? deriveFieldErrors(ex.getMessage())
                : ex.getFieldErrors();

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "Bad Request");
        body.put("message", nonBlankMessage(ex.getMessage(), fields));
        body.put(FIELD_ERRORS_KEY, fieldErrorsArray(fields));

        return ResponseEntity.badRequest().body(body);
    }

    /**
     * WIKI4AI-197 (D1): a vault v2 request whose assumptions no longer match the
     * database — a key that is already initialised, or a re-encryption batch in which
     * at least one row changed since the client read it.
     *
     * The whole batch is refused and nothing in it was written, which is why the body
     * lists the ids: the client has to know which rows to re-read before it can retry,
     * and it must not assume the other rows of the batch moved.
     */
    @ExceptionHandler(VaultV2ConflictException.class)
    public ResponseEntity<Map<String, Object>> handleVaultV2Conflict(VaultV2ConflictException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "Conflict");
        body.put("message", ex.getMessage());
        if (!ex.getConflictingIds().isEmpty()) {
            body.put("conflictingIds", ex.getConflictingIds());
        }
        if (!ex.getReasons().isEmpty()) {
            body.put("reasons", ex.getReasons());
        }

        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * WIKI4AI-219: a reservation refused because the resource is enabled but has no
     * room for what was asked.
     *
     * <p>The four keys every error body here already carries are unchanged, and the
     * message is the sentence {@code ResourceService} has always thrown (D-85). What is
     * added is the part that makes the answer actionable: {@code heldBy} names the
     * live holdings — an ARRAY, because a resource with capacity &gt; 1 is usually held
     * by several actors and naming one of them would be a guess — and {@code until} is
     * the latest {@code expiresAt} among them.
     *
     * <p>{@code until} is the moment after which the resource is certainly free in
     * full. It is NOT the moment a slot becomes free for this caller: another actor can
     * take what frees up first, and a new holding can push the busy period further out.
     * A caller that waits until {@code until} still has to try, and still can lose.
     */
    @ExceptionHandler(CapacityConflictException.class)
    public ResponseEntity<Map<String, Object>> handleCapacityConflict(CapacityConflictException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.CONFLICT.value());
        body.put("error", "Conflict");
        body.put("message", ex.getMessage());
        body.put("resourceKey", ex.getResourceKey());
        body.put("requestedSlots", ex.getRequestedSlots());
        body.put("availableSlots", ex.getAvailableSlots());

        List<Map<String, Object>> heldBy = new ArrayList<>();
        for (CapacityConflictException.Holder holder : ex.getHolders()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("actorId", holder.actorId());
            entry.put("handle", holder.handle());
            entry.put("slots", holder.slots());
            entry.put("until", holder.expiresAt() == null ? null : holder.expiresAt().toString());
            heldBy.add(entry);
        }
        body.put("heldBy", heldBy);
        if (ex.getUntil() != null) {
            body.put("until", ex.getUntil().toString());
        }

        return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
    }

    /**
     * Handle illegal argument exceptions (e.g., duplicate name, invalid file format).
     * Returns 403 Forbidden for ownership violations, 409 Conflict for business rule violations,
     * or 400 Bad Request for validation errors.
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(
            IllegalArgumentException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());

        String message = ex.getMessage() != null ? ex.getMessage() : "";

        // Ownership/access violations (e.g., vault entry belongs to another user) -> 403
        if (message.contains("does not belong")) {
            body.put("status", HttpStatus.FORBIDDEN.value());
            body.put("error", "Forbidden");
        } else if (message.contains("Invalid file format")) {
            // Validation errors -> 400
            body.put("status", HttpStatus.BAD_REQUEST.value());
            body.put("error", "Bad Request");
            // WIKI4AI-248: only the 400 branch gets fieldErrors — 403 and 409 are not
            // "a field of your request is wrong" and must not start claiming they are.
            body.put(FIELD_ERRORS_KEY, fieldErrorsArray(singleField("file", message)));
        } else {
            // Business rule violations -> 409
            body.put("status", HttpStatus.CONFLICT.value());
            body.put("error", "Conflict");
        }
        body.put("message", ex.getMessage());

        return ResponseEntity.status((Integer) body.get("status")).body(body);
    }

    /**
     * Handle max upload size exceeded exceptions.
     * Returns 413 Payload Too Large with a descriptive message.
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleMaxUploadSize(
            MaxUploadSizeExceededException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.PAYLOAD_TOO_LARGE.value());
        body.put("error", "Payload Too Large");
        body.put("message", "File size exceeds the maximum allowed upload size (10MB)");

        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(body);
    }

    /**
     * Handle malformed multipart requests (e.g. missing/incorrect boundary because a
     * client sent a non-multipart Content-Type for a file upload). Returns 400 Bad
     * Request instead of a raw 500 - this happens during request argument binding,
     * before the controller method body runs, so it can't be caught there.
     */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<Map<String, Object>> handleMultipartException(
            MultipartException ex) {

        String message = "Invalid file upload request: " + ex.getMessage();
        Map<String, String> fields = singleField("file", message);

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.BAD_REQUEST.value());
        body.put("error", "Bad Request");
        body.put("message", message);
        body.put(FIELD_ERRORS_KEY, fieldErrorsArray(fields));

        return ResponseEntity.badRequest().body(body);
    }

    /**
     * WIKI4AI-139: handle a per-token rate limit breach. Returns 429 Too Many
     * Requests with a {@code Retry-After} header so a well-behaved client knows how
     * long to back off instead of retrying immediately.
     * <p>
     * This is an addition, not a re-mapping: every handler above keeps its own
     * status. It also guarantees the throttle can never escape as a 500 — a rate
     * limit is a normal outcome of normal traffic, not a server fault.
     */
    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<Map<String, Object>> handleRateLimitExceeded(
            RateLimitExceededException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.TOO_MANY_REQUESTS.value());
        body.put("error", "Too Many Requests");
        body.put("message", ex.getMessage());
        body.put("retryAfterSeconds", ex.getRetryAfterSeconds());

        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(ex.getRetryAfterSeconds()))
                .body(body);
    }

    /**
     * WIKI4AI-149: handle a work item comment whose payload breaks the contract of
     * its kind. Returns 422 Unprocessable Entity with the kind and every field that
     * broke it.
     * <p>
     * <b>This is an addition, not a re-mapping.</b> Every handler above keeps its own
     * status and its own body — in particular {@code IllegalArgumentException → 409}
     * and {@code MethodArgumentNotValidException → 400} are untouched, which is what
     * keeps the work_items tests green. Nothing here widens an existing mapping
     * either: {@link CommentContractException} extends {@link RuntimeException}
     * directly, so no exception that used to reach one of the existing handlers can
     * now reach this one. 422 is reachable from exactly one class.
     * <p>
     * Why 422 and not 400: 400 is the answer to a malformed request — a required
     * field of the request is missing ({@code body}), or the request names something
     * the API does not have ({@code kind}). 422 is the answer to a request that was
     * fully understood, where the payload simply does not satisfy the contract its
     * kind has to satisfy. The two need different fixes, so they need different
     * statuses; {@code WorkItemCommentService} is where the line between them is
     * drawn.
     */
    @ExceptionHandler(CommentContractException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public ResponseEntity<Map<String, Object>> handleCommentContract(
            CommentContractException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.UNPROCESSABLE_ENTITY.value());
        body.put("error", "Unprocessable Entity");
        body.put("message", ex.getMessage());
        body.put("kind", ex.getKind());
        body.put("violations", ex.getViolations());

        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    /**
     * WIKI4AI-234: handle a write whose text carries a secret. 422 for the same
     * reason as the comment contract: the request was parsed and understood, its
     * content just breaks the no-secrets rule of the coordination layer.
     * <p>
     * <b>Addition, not re-mapping</b> — {@link SecretsRejectedException} extends
     * RuntimeException directly and is thrown by exactly one class
     * ({@code SecretGuardService}), so no existing mapping changes.
     * <p>
     * The body names each finding by KIND and POSITION only. It never quotes the
     * matched value: an error channel is exactly where a leaked secret must not
     * land a second time.
     */
    @ExceptionHandler(SecretsRejectedException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public ResponseEntity<Map<String, Object>> handleSecretsRejected(
            SecretsRejectedException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.UNPROCESSABLE_ENTITY.value());
        body.put("error", "Unprocessable Entity");
        body.put("message", ex.getMessage());
        body.put("findings", ex.getFindings());

        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    /**
     * WIKI4AI-236 vrstva 2: handle a {@code done} transition that the item's
     * project forbids by its definition of done. 422 — the card's own word — for
     * the same reason as the two handlers above: the request was parsed and
     * understood, and the item simply does not carry what the project's definition
     * demands. WIKI4AI-150's 409 ({@code RESULT_COMMENT_REQUIRED}) is untouched
     * and still answers "no result comment at all"; this one answers "the result
     * is not what this project calls done".
     * <p>
     * <b>Addition, not re-mapping</b> — {@link DefinitionOfDoneException} extends
     * RuntimeException directly and is thrown by exactly one method
     * ({@code WorkItemService.requireDefinitionOfDoneForDone}), which runs only
     * for projects that carry a definition. No existing mapping changes.
     */
    @ExceptionHandler(DefinitionOfDoneException.class)
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    public ResponseEntity<Map<String, Object>> handleDefinitionOfDone(
            DefinitionOfDoneException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.UNPROCESSABLE_ENTITY.value());
        body.put("error", "Unprocessable Entity");
        body.put("message", ex.getMessage());

        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(body);
    }

    /**
     * WIKI4AI-171: handle a request whose path no controller maps.
     * <p>
     * Spring 6.1 answers an unmapped path through the default resource handler: the
     * {@code /**} registration matches, finds no resource, and throws
     * {@link NoResourceFoundException} — the message the client used to see was
     * {@code "No static resource api/v1/auth/whoami."} carried in a <b>500</b>, because
     * this advice had no handler for that class and the exception fell through to the
     * catch-all below. A URL that does not exist is not a server fault: the answer is
     * 404, and 500 stays what it always was — the answer to a real internal error.
     * <p>
     * <b>This is an addition, not a re-mapping.</b> Every handler above keeps its own
     * exception class, its own status and its own body. The handler is routed by the
     * concrete class {@code NoResourceFoundException} and by nothing else, so no
     * exception that used to reach an existing handler can reach this one:
     * {@code NoResourceFoundException} extends {@link jakarta.servlet.ServletException},
     * which is not a superclass of anything the other handlers answer. Specificity, not
     * order, decides the outcome — {@link Exception} is the least specific handler
     * Spring can pick, so it stays the last resort.
     * <p>
     * The alternative fix — {@code spring.web.resources.add-mappings=false}, which stops
     * the resource handler from being registered at all — was measured and rejected:
     * this backend serves springdoc's swagger-ui through Spring's resource handling, and
     * turning the mappings off removes it. {@code HttpStatusFallbackTest} asserts
     * {@code /swagger-ui.html}, {@code /v3/api-docs} and {@code /actuator/health} still
     * answer, which is what proves the mappings were left on.
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNoResourceFound(
            NoResourceFoundException ex) {

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.NOT_FOUND.value());
        body.put("error", "Not Found");
        body.put("message", "No endpoint " + ex.getHttpMethod() + " " + ex.getResourcePath());
        body.put("path", ex.getResourcePath());

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }

    /**
     * Catch-all handler for unhandled exceptions.
     * Returns 500 Internal Server Error with a fixed message (WIKI4AI-197, REV-2 P0 #10).
     * <p>
     * The message used to be {@code ex.getMessage()}, which is not a status — it is
     * whatever the library that threw happened to say. For this application that meant
     * Hibernate ("could not extract ResultSet: ERROR: relation "documents" does not
     * exist"), Jackson, the pgvector driver and the KDBX parser were all writing into a
     * public response body. Those strings name tables, columns, SQL fragments and file
     * internals to whoever sent the request, and an exception message can carry the values
     * it was formatting — a duplicate key message quotes the key, and a vault or token
     * error can quote a secret.
     * <p>
     * A 500 is a promise that the server could not complete the request; it is not a
     * promise about why, and the reader of a 500 is usually a client that cannot act on
     * the detail anyway. The detail goes to the log, with the stack trace, which is where
     * someone who can act on it will look for it.
     * <p>
     * The body keeps its shape — same keys, same status, and the same fallback string
     * that clients already saw whenever an exception had no message — so nothing that
     * parses a 500 today has to change.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleGeneralException(
            Exception ex) {

        // The one place the real reason is recorded. Logged at ERROR with the trace, so a
        // generic body does not mean a generic diagnosis.
        log.error("Unhandled exception occurred: {}", ex.getClass().getName(), ex);

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", LocalDateTime.now().toString());
        body.put("status", HttpStatus.INTERNAL_SERVER_ERROR.value());
        body.put("error", "Internal Server Error");
        body.put("message", "An unexpected error occurred");

        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
    }
}
