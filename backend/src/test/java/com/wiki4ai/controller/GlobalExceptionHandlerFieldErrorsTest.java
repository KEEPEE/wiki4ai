package com.wiki4ai.controller;

import com.wiki4ai.exception.BadRequestException;
import com.wiki4ai.exception.CommentContractException;
import com.wiki4ai.service.WorkItemCommentContract;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.LIST;
import static org.assertj.core.api.InstanceOfAssertFactories.MAP;

/**
 * WIKI4AI-248 (first half): a 400 says which field it is about.
 * <p>
 * Like {@code GlobalExceptionHandlerStatusMappingTest}, this calls the advice's own
 * handler methods — no Spring context, no MockMvc — because what is under test is the
 * body the advice writes, and the wire tests ({@code ActorControllerTest},
 * {@code WorkItemControllerTest}, {@code WorkItemCommentIntegrationTest}) only add
 * that the mapping from exception to handler still happens.
 * <p>
 * The property the whole card rests on is that this is an <b>addition</b>:
 * <ul>
 *   <li>{@code error}, {@code message}, {@code status}, {@code timestamp} and — for
 *   bean validation — {@code errors} keep the values they had, so a consumer reading
 *   only {@code message} sees the same sentence;</li>
 *   <li>the 422 body of WIKI4AI-149 is <b>not</b> touched: it already had a machine
 *   shape ({@code violations}), and giving it {@code fieldErrors} too would put two
 *   names on one concept and break the consumers that read {@code violations}.</li>
 * </ul>
 * The one thing that is not preserved is an empty {@code message}: {@code POST
 * /api/v1/actors} with no {@code handle} used to answer with an {@code errors} map and
 * no message at all. That is the case the card measured, and it is asserted here.
 */
@DisplayName("GlobalExceptionHandler: 400 bodies name their field (WIKI4AI-248)")
class GlobalExceptionHandlerFieldErrorsTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    private static Map<String, Object> body(ResponseEntity<Map<String, Object>> response) {
        assertThat(response.getStatusCode().value())
                .as("every case under test is a 400")
                .isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(response.getBody()).isNotNull();
        return response.getBody();
    }

    /** The {@code fieldErrors} array, typed. */
    private static List<Map<String, Object>> fieldErrors(Map<String, Object> body) {
        assertThat(body).containsKey(GlobalExceptionHandler.FIELD_ERRORS_KEY);
        return (List<Map<String, Object>>) (List<?>) body.get(GlobalExceptionHandler.FIELD_ERRORS_KEY);
    }

    private static Map<String, Object> onlyFieldError(Map<String, Object> body) {
        List<Map<String, Object>> entries = fieldErrors(body);
        assertThat(entries).as("one bad field → one entry").hasSize(1);
        return entries.get(0);
    }

    /**
     * Builds the exception bean validation throws for a request body, the way Spring
     * does: a binding result carrying one field error.
     */
    private static MethodArgumentNotValidException beanValidation(String field, String message)
            throws Exception {
        Method method = SampleRequest.class.getDeclaredMethod("handle", String.class);
        BeanPropertyBindingResult binding =
                new BeanPropertyBindingResult(new SampleRequest(), "actorCreateDTO");
        binding.addError(new FieldError("actorCreateDTO", field, message));
        return new MethodArgumentNotValidException(new MethodParameter(method, 0), binding);
    }

    /** Only needed to build a real MethodArgumentNotValidException. */
    private static class SampleRequest {
        @SuppressWarnings("unused")
        void handle(String value) {
        }
    }

    // ── the measured case: POST /actors with no handle ────────────────────────

    @Nested
    @DisplayName("bean validation (POST /api/v1/actors without handle)")
    class BeanValidation {

        @Test
        @DisplayName("the empty message ends: the body now says what the errors map already knew")
        void messageIsNeverBlank() throws Exception {
            Map<String, Object> body = body(handler.handleValidationExceptions(
                    beanValidation("handle", "Actor handle is required")));

            assertThat(body.get("message"))
                    .as("measured on dev: 'message' was an empty string while 'errors' carried "
                            + "{\"handle\": \"Actor handle is required\"} — the machine half was "
                            + "there, the human half was not")
                    .isNotNull()
                    .asString()
                    .isNotBlank()
                    .isEqualTo("Actor handle is required");
        }

        @Test
        @DisplayName("fieldErrors names the request field, exactly once")
        void fieldErrorsNamesTheRequestField() throws Exception {
            Map<String, Object> body = body(handler.handleValidationExceptions(
                    beanValidation("handle", "Actor handle is required")));

            Map<String, Object> entry = onlyFieldError(body);
            assertThat(entry)
                    .containsOnly(
                            Map.entry("field", "handle"),
                            Map.entry("message", "Actor handle is required"));
        }

        @Test
        @DisplayName("'errors' keeps its exact previous content — the addition does not replace it")
        void errorsMapIsUntouched() throws Exception {
            Map<String, Object> body = body(handler.handleValidationExceptions(
                    beanValidation("handle", "Actor handle is required")));

            assertThat(body.get("errors"))
                    .asInstanceOf(MAP)
                    .containsExactly(Map.entry("handle", "Actor handle is required"));
            assertThat(body)
                    .as("the keys a consumer had before are all still there")
                    .containsKeys("timestamp", "status", "error", "errors", "message");
        }

        @Test
        @DisplayName("two failing fields → two entries, in the order the fields were reported")
        void everyFailingFieldGetsAnEntry() throws Exception {
            Method method = SampleRequest.class.getDeclaredMethod("handle", String.class);
            BeanPropertyBindingResult binding =
                    new BeanPropertyBindingResult(new SampleRequest(), "actorCreateDTO");
            binding.addError(new FieldError("actorCreateDTO", "handle", "Actor handle is required"));
            binding.addError(new FieldError("actorCreateDTO", "kind", "Kind must be at most 16 characters"));

            Map<String, Object> body = body(handler.handleValidationExceptions(
                    new MethodArgumentNotValidException(new MethodParameter(method, 0), binding)));

            assertThat(fieldErrors(body))
                    .extracting(entry -> entry.get("field"))
                    .containsExactly("handle", "kind");
            assertThat(body.get("message"))
                    .asString()
                    .contains("Actor handle is required")
                    .contains("Kind must be at most 16 characters");
        }
    }

    // ── the measured cases that come from the service layer ───────────────────

    @Nested
    @DisplayName("BadRequestException: the field is named, the message is word for word what it was")
    class ServiceLayerBadRequest {

        /**
         * @param message the sentence, copied from the measured dev response
         * @param field   the request field the client has to change
         */
        private void assertNamesOneField(String message, String field) {
            Map<String, Object> body = body(handler.handleBadRequest(new BadRequestException(message)));

            Map<String, Object> entry = onlyFieldError(body);
            assertThat(entry.get("field")).isEqualTo(field);
            assertThat(body.get("message"))
                    .as("the sentence a consumer reads today is not rewritten")
                    .isEqualTo(message);
        }

        @Test
        @DisplayName("POST /work-items without projectId → projectId")
        void missingProjectId() {
            assertNamesOneField("Parameter 'projectId' is required", "projectId");
        }

        @Test
        @DisplayName("POST /work-items/{id}/comments with an unknown kind → kind")
        void unknownKind() {
            assertNamesOneField("Unknown kind 'neznamy'. Allowed values: blocker, decision, note",
                    "kind");
        }

        @Test
        @DisplayName("PUT /work-items/{id} with an unknown status → status")
        void unknownStatus() {
            assertNamesOneField("Unknown status 'blbost'. Allowed values: backlog, blocked, ready",
                    "status");
        }

        @Test
        @DisplayName("a payload key that cannot be read → that key, not 'payload'")
        void unreadablePayloadKey() {
            assertNamesOneField("Invalid payload field: 'supersedes' must be an array of comment ids",
                    "supersedes");
        }

        @Test
        @DisplayName("a query parameter with an unreadable value → the parameter the client typed")
        void badQueryParameter() {
            assertNamesOneField("Invalid value for parameter 'needs_human': 'yes'. Allowed values: true, false",
                    "needs_human");
        }

        @Test
        @DisplayName("a body key the controller itself rejects → that key")
        void keyNamedByTheController() {
            // Thrown in ActorInboxController, not in a service: no field was declared, so
            // the handler reads it out of the sentence it owns.
            assertNamesOneField("Field 'eventId' must be a number", "eventId");
            assertNamesOneField("Field 'before' must be an ISO 8601 timestamp or an inbox cursor",
                    "before");
        }

        @Test
        @DisplayName("a field the throw site declared is used verbatim, not re-derived")
        void declaredFieldWins() {
            Map<String, Object> body = body(handler.handleBadRequest(
                    new BadRequestException("Comment body is required", "body")));

            assertThat(onlyFieldError(body))
                    .containsOnly(
                            Map.entry("field", "body"),
                            Map.entry("message", "Comment body is required"));
        }

        @Test
        @DisplayName("several payload keys → one entry each, and a message that summarizes them")
        void severalFieldsAreListedAndSummarized() {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("supersedes", "'supersedes' must be an array of comment ids");
            fields.put("resets_queue", "'resets_queue' must be true or false");

            Map<String, Object> body = body(handler.handleBadRequest(
                    new BadRequestException("Invalid payload field: " + String.join("; ", fields.values()),
                            fields)));

            assertThat(fieldErrors(body))
                    .extracting(entry -> entry.get("field"))
                    .containsExactly("supersedes", "resets_queue");
            assertThat(body.get("message"))
                    .asString()
                    .contains("'supersedes' must be an array of comment ids")
                    .contains("'resets_queue' must be true or false");
        }

        @Test
        @DisplayName("a message that names no field says so instead of inventing a key")
        void unattributedMessageIsNotGuessedAt() {
            Map<String, Object> body = body(handler.handleBadRequest(
                    new BadRequestException("Actor 7 is archived and cannot send heartbeats")));

            assertThat(onlyFieldError(body).get("field"))
                    .as("the sentinel: the handler will not claim a field it does not know")
                    .isEqualTo("request");
            assertThat(body.get("message")).asString()
                    .isEqualTo("Actor 7 is archived and cannot send heartbeats");
        }
    }

    // ── message is never blank ────────────────────────────────────────────────

    @Nested
    @DisplayName("an empty message is no longer possible")
    class MessageIsNeverBlank {

        @Test
        @DisplayName("a blank message is replaced by the summary of the fields")
        void blankMessageIsSummarized() {
            Map<String, Object> body = body(handler.handleBadRequest(
                    new BadRequestException("   ", "expires_at")));

            assertThat(body.get("message"))
                    .isNotNull()
                    .asString()
                    .isNotBlank()
                    .isEqualTo("Invalid value for field 'expires_at'");
            assertThat(onlyFieldError(body).get("field")).isEqualTo("expires_at");
        }

        @Test
        @DisplayName("a message-less exception still answers with a non-empty message")
        void nullMessageIsSummarized() {
            Map<String, Object> body = body(handler.handleBadRequest(new BadRequestException(null)));

            assertThat(body.get("message"))
                    .isNotNull()
                    .asString()
                    .isNotBlank();
        }
    }

    // ── the neighbouring contract: 422 stays exactly as it was ────────────────

    @Nested
    @DisplayName("the 422 body of WIKI4AI-149 is not touched")
    class The422ContractIsUnchanged {

        @Test
        @DisplayName("violations keeps its keys and its strings; no fieldErrors appears")
        void violationsAreUnchanged() {
            ResponseEntity<Map<String, Object>> response = handler.handleCommentContract(
                    new CommentContractException("result",
                            List.of("'next' is required", "'artifacts' is required")));

            assertThat(response.getStatusCode().value()).isEqualTo(422);
            assertThat(response.getBody())
                    .as("422 already had a machine shape; a second name for it would split the "
                            + "contract and break consumers reading 'violations'")
                    .doesNotContainKey(GlobalExceptionHandler.FIELD_ERRORS_KEY)
                    .containsOnlyKeys("timestamp", "status", "error", "message", "kind", "violations");
            assertThat(response.getBody().get("violations"))
                    .asInstanceOf(LIST)
                    .containsExactly("'next' is required", "'artifacts' is required");
        }
    }

    // ── the payload keys of the hygiene check are the client's own keys ───────

    @Nested
    @DisplayName("hygiene violations are keyed by the payload key the client wrote")
    class HygieneFields {

        @Test
        @DisplayName("supersedes as a string names 'supersedes', and the sentence is unchanged")
        void keyIsThePayloadKey() {
            Map<String, Object> payload = Map.of("supersedes", "12");

            Map<String, String> keyed = WorkItemCommentContract.hygieneFieldViolations(payload);
            assertThat(keyed).containsOnlyKeys("supersedes");
            assertThat(keyed.get("supersedes"))
                    .isEqualTo("'supersedes' must be an array of comment ids");

            assertThat(WorkItemCommentContract.hygieneViolations(payload))
                    .as("the list the 400 message is joined from is unchanged")
                    .containsExactly("'supersedes' must be an array of comment ids");
        }

        @Test
        @DisplayName("two unreadable keys → two entries, in the order the keys are named")
        void twoKeys() {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("supersedes", "12");
            payload.put("resets_queue", "yes");

            assertThat(WorkItemCommentContract.hygieneFieldViolations(payload).keySet())
                    .containsExactly("supersedes", "resets_queue");
        }
    }
}
